// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.lynnhou.bridge;

import android.content.Context;
import java.io.File;

/**
 * 夜间保活看门狗：一个不依赖本应用的独立 Root shell（改造自上一代 RootFreezeGuard 的实战设计）。
 *
 * <p>ColorOS 的「睡眠待机优化」会在夜里冻结（cgroup freezer）或直接查杀前台服务进程，
 * 即使用户已给电池「不受限制」并加锁。app 一死，血氧 0x24 不再下发、睡眠/心率窗口出现空洞，
 * 早晨 OPPO 健康一片「需关注」。app 内部的 AlarmManager 看门狗同样会被休眠策略压住，
 * 所以必须有一个活在外面的东西来救它——本类用 {@code su} 起一个 shell 循环：</p>
 *
 * <ul>
 *   <li>健康检查优先看 bridge_prefs.xml 的 mtime：服务每 20 秒心跳都会重写该文件，
 *       mtime 停在两分钟以前 = 进程被冻结或已死；比 pidof/cgroup 路径更稳（进程名超 15
 *       字符被截断、ColorOS 的 freezer 路径各版本不一）。</li>
 *   <li>冻结 → 直接往 cgroup.freeze 写 0 解冻，等服务自己恢复心跳。</li>
 *   <li>死亡 → 用 root 的 {@code am start-foreground-service} 拉起 BandSyncService
 *       （root 不受后台启动限制；onCreate 先 startForeground，无 5 秒超时风险）。
 *       只有 bridge_enabled=true 才拉起，尊重用户主动停止。</li>
 *   <li>补授权：启动时一次完整授权（通知使用权、免打扰访问、电池白名单、后台 appop、
 *       ColorOS 自启动/关联启动），之后每约 10 分钟轻量重发一遍前四项，防系统夜间静默回收。</li>
 * </ul>
 *
 * <p>shell 不持有任何属于本应用的管道：所有日志由脚本自己追加到 no_backup 下的
 * night-guard.log，进程被杀也不影响脚本。启停由 flag 文件（night-guard.enable）控制，
 * 开关关闭或用户停止桥接即退出。重启后由 BootReceiver / MainActivity onResume 重新拉起。
 * 命令全部是固定字符串拼接，无任何用户输入到达 shell。</p>
 */
public final class NightGuard {
    static final long POLL_SECONDS = 45;
    /** 心跳 mtime 超过该秒数视为冻结/死亡（心跳周期 20 s，留足余量）。 */
    static final int STALE_SECONDS = 120;
    /** 轻量补授权周期（秒）。 */
    static final int GRANT_INTERVAL_SECONDS = 600;
    static final String ENABLE_FLAG = "night-guard.enable";
    static final String LOCK_FILE = "night-guard.lock";
    static final String LOG_FILE = "night-guard.log";
    private static final String PKG = "io.github.lynnhou.bridge";
    private static final String LISTENER =
            "io.github.lynnhou.bridge/io.github.lynnhou.bridge.BridgeNotificationListener";
    private static final String SERVICE =
            "io.github.lynnhou.bridge/io.github.lynnhou.bridge.BandSyncService";
    private static final String STARTUP_GRANT =
            "io.github.lynnhou.bridge.oppo.service.RootStartupGrant";
    private static final String OPPO_HEALTH = "com.heytap.health";
    private static final Object LOCK = new Object();
    private static boolean started;
    private static Process process;

    private NightGuard() {}

    /** Absolute path the guard shell appends its log lines to. */
    static File logFile(Context context) {
        return new File(context.getNoBackupFilesDir(), LOG_FILE);
    }

    private static File enableFlag(Context context) {
        return new File(context.getNoBackupFilesDir(), ENABLE_FLAG);
    }

    private static File lockFile(Context context) {
        return new File(context.getNoBackupFilesDir(), LOCK_FILE);
    }

    /**
     * The whole guard, one shell script assembled from trusted constants only.
     *
     * <p>Notes kept from the battle-tested predecessor:
     * no pipe owned by this app (log goes to the file the script itself appends to);
     * the lock records pid + boot_id so a rebooted pid number can never look alive;
     * escalate the sleep on repeated start failures; keep to plain expansions so a busy
     * box never waits on a child mid-decision (internal $(( )) arithmetic stays).</p>
     */
    static String guardScript(int uid, String dir, String apk) {
        String flag = dir + "/" + ENABLE_FLAG;
        String lock = dir + "/" + LOCK_FILE;
        String log = dir + "/" + LOG_FILE;
        String prefs = "/data/data/" + PKG + "/shared_prefs/bridge_prefs.xml";
        return "GUARD_FLAG='" + flag + "'; GUARD_LOCK='" + lock + "'; GUARD_LOG='" + log + "'; "
                + "GUARD_UID=" + uid + "; GUARD_PREFS='" + prefs + "'; GUARD_APK='" + apk + "'; "
                // Lock: same boot + live pid means a guard is already watching this app.
                + "GUARD_BOOT=; IFS= read -r GUARD_BOOT 2>/dev/null < /proc/sys/kernel/random/boot_id; "
                + "if [ -f \"$GUARD_LOCK\" ]; then "
                + "OLD=; OLD_BOOT=; "
                + "{ IFS= read -r OLD; IFS= read -r OLD_BOOT; } 2>/dev/null < \"$GUARD_LOCK\"; "
                + "if [ -n \"$OLD\" ] && [ \"$OLD_BOOT\" = \"$GUARD_BOOT\" ] && kill -0 \"$OLD\" 2>/dev/null"
                + "; then exit 0; fi; fi; "
                + "echo $$ > \"$GUARD_LOCK\"; echo \"$GUARD_BOOT\" >> \"$GUARD_LOCK\"; "
                + "echo \"boot $(date '+%m-%d %H:%M:%S')\" >> \"$GUARD_LOG\"; "
                // One full grant pass per guard lifetime: notification listener, DND access,
                // doze whitelist, background appop, and the ColorOS auto/associate-start grant.
                + "cmd notification allow_listener " + LISTENER + " >/dev/null 2>>\"$GUARD_LOG\""
                + " || echo 'grant listener failed' >> \"$GUARD_LOG\"; "
                + "cmd notification allow_dnd " + PKG + " >/dev/null 2>>\"$GUARD_LOG\""
                + " || echo 'grant dnd skipped' >> \"$GUARD_LOG\"; "
                + "cmd deviceidle whitelist +" + PKG + " >/dev/null 2>>\"$GUARD_LOG\""
                + " || echo 'grant idle failed' >> \"$GUARD_LOG\"; "
                + "cmd appops set " + PKG + " RUN_ANY_IN_BACKGROUND allow >/dev/null 2>>\"$GUARD_LOG\""
                + " || echo 'grant appop failed' >> \"$GUARD_LOG\"; "
                + "CLASSPATH=\"$GUARD_APK\" /system/bin/app_process /system/bin "
                + STARTUP_GRANT + " " + PKG + " " + OPPO_HEALTH + " >/dev/null 2>>\"$GUARD_LOG\""
                + " || echo 'grant autostart skipped' >> \"$GUARD_LOG\"; "
                + "echo 'boot grants done' >> \"$GUARD_LOG\"; "
                + "GUARD_FAIL=0; GUARD_N=0; "
                + "while [ -f \"$GUARD_FLAG\" ]; do "
                // Light grants every ~10 minutes: listener / dnd / idle / appop again, in case
                // ColorOS silently strips one overnight (the "morning permission popup").
                + "GUARD_N=$((GUARD_N + 1)); "
                + "if [ $((GUARD_N % " + Math.max(1, GRANT_INTERVAL_SECONDS / (int) POLL_SECONDS)
                + ")) = 0 ]; then "
                + "cmd notification allow_listener " + LISTENER + " >/dev/null 2>>\"$GUARD_LOG\""
                + " || echo 'regrant listener failed' >> \"$GUARD_LOG\"; "
                + "cmd notification allow_dnd " + PKG + " >/dev/null 2>>\"$GUARD_LOG\""
                + " || true; "
                + "cmd deviceidle whitelist +" + PKG + " >/dev/null 2>>\"$GUARD_LOG\""
                + " || true; "
                + "cmd appops set " + PKG + " RUN_ANY_IN_BACKGROUND allow >/dev/null 2>>\"$GUARD_LOG\""
                + " || true; fi; "
                // Liveness: the 20 s heartbeat rewrites bridge_prefs.xml, so a fresh mtime
                // proves the service is alive AND running. Anything fresher than 120 s: sleep.
                + "GUARD_M=$(stat -c %Y \"$GUARD_PREFS\" 2>/dev/null) || GUARD_M=; "
                + "GUARD_NOW=$(date +%s); "
                + "if [ -n \"$GUARD_M\" ] && [ $((GUARD_NOW - GUARD_M)) -lt " + STALE_SECONDS
                + " ]; then GUARD_FAIL=0; sleep " + POLL_SECONDS + "; continue; fi; "
                // Stale or unreadable: freeze-thaw first (ColorOS app freezer), then re-check.
                + "set -- /sys/fs/cgroup/apps/uid_$GUARD_UID/pid_*/cgroup.freeze; "
                + "GUARD_ALIVE=0; "
                + "for f in \"$@\"; do "
                + "[ -f \"$f\" ] || continue; "
                + "GUARD_ALIVE=1; "
                + "v=; IFS= read -r v 2>/dev/null < \"$f\"; "
                + "if [ \"$v\" = 1 ]; then "
                + "p=${f%/cgroup.freeze}; "
                + "echo 0 2>/dev/null > \"$f\" && echo \"thaw ${p##*/} $(date '+%H:%M:%S')\" >> \"$GUARD_LOG\"; "
                + "fi; done; "
                + "if [ \"$GUARD_ALIVE\" = 1 ]; then "
                + "sleep 10; "
                + "GUARD_M=$(stat -c %Y \"$GUARD_PREFS\" 2>/dev/null) || GUARD_M=; "
                + "GUARD_NOW=$(date +%s); "
                + "if [ -n \"$GUARD_M\" ] && [ $((GUARD_NOW - GUARD_M)) -lt " + STALE_SECONDS
                + " ]; then GUARD_FAIL=0; sleep " + POLL_SECONDS + "; continue; fi; fi; "
                // Dead (or never started): only resurrect a bridge the user deliberately enabled.
                + "if ! grep -q 'name=\"bridge_enabled\" value=\"true\"' \"$GUARD_PREFS\" 2>/dev/null"
                + "; then sleep " + POLL_SECONDS + "; continue; fi; "
                + "echo \"start $(date '+%m-%d %H:%M:%S')\" >> \"$GUARD_LOG\"; "
                + "if am start-foreground-service --user 0 -a " + BandSyncService.ACTION_START
                + " -n " + SERVICE + " >/dev/null 2>&1; then "
                + "echo start-sent >> \"$GUARD_LOG\"; GUARD_FAIL=0; "
                + "else "
                + "echo start-failed >> \"$GUARD_LOG\"; "
                + "case $GUARD_FAIL in 0) GUARD_FAIL=1;; 1) GUARD_FAIL=2;; "
                + "2) GUARD_FAIL=3;; *) GUARD_FAIL=4;; esac; fi; "
                + "case $GUARD_FAIL in "
                + "0) sleep " + POLL_SECONDS + ";; "
                + "1) sleep 20;; 2) sleep 40;; 3) sleep 90;; *) sleep 300;; esac; "
                + "done; "
                + "rm -f \"$GUARD_LOCK\"; "
                + "echo \"exit $(date '+%m-%d %H:%M:%S')\" >> \"$GUARD_LOG\"";
    }

    /**
     * Creates the flag the shell watches, then starts the shell. Safe to call more than once:
     * a guard that is still running (pid + boot id in the lock) exits immediately on its own.
     *
     * @return true when the shell was actually spawned; false when su is unavailable.
     */
    public static boolean start(Context context) {
        if (context == null) return false;
        Context app = context.getApplicationContext() == null ? context : context.getApplicationContext();
        File flag = enableFlag(app);
        try {
            if (!flag.exists() && !flag.createNewFile() && !flag.exists()) return false;
        } catch (Exception failure) {
            return false;
        }
        int uid = app.getApplicationInfo().uid;
        String apk = app.getPackageCodePath();
        synchronized (LOCK) {
            if (started && process != null && isAlive(process)) return true;
            started = true;
        }
        String script = guardScript(uid, app.getNoBackupFilesDir().getAbsolutePath(), apk);
        try {
            // No pipes: the shell must never depend on this process to drain its output.
            // The script appends to night-guard.log itself; both streams join the same file.
            Process spawned = new ProcessBuilder("su", "-c", script)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile(app)))
                    .start();
            synchronized (LOCK) { process = spawned; }
            SyncLog.append(app, "guard", "夜间保活看门狗已启动（独立 Root 进程守护）");
            return true;
        } catch (Exception unavailable) {
            synchronized (LOCK) { started = false; process = null; }
            SyncLog.append(app, "guard", "夜间保活看门狗不可用 · " + unavailable.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Drops the flag so the shell leaves on its next turn. The live shell removes its own
     * lock on exit; when no tracked shell is alive, remove a stale lock here instead.
     */
    public static void stop(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext() == null ? context : context.getApplicationContext();
        try {
            if (enableFlag(app).delete()) SyncLog.append(app, "guard", "夜间保活看门狗已停止");
        } catch (RuntimeException ignored) { }
        Process running;
        synchronized (LOCK) {
            running = process;
            started = false;
            process = null;
        }
        if (running == null || !isAlive(running)) {
            try { lockFile(app).delete(); } catch (RuntimeException ignored) { }
        }
    }

    private static boolean isAlive(Process candidate) {
        try {
            candidate.exitValue();
            return false;
        } catch (IllegalThreadStateException running) {
            return true;
        }
    }
}
