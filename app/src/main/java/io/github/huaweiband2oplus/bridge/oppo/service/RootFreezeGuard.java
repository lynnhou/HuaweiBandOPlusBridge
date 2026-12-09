// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.service;

import android.content.Context;
import io.github.huaweiband2oplus.bridge.oppo.data.SessionLog;
import java.io.File;

/**
 * Keeps the bridge alive from an independent root shell.
 *
 * <p>ColourOS freezes a cached process through the framework freezer: system_server writes 1 to
 * {@code /sys/fs/cgroup/apps/uid_<uid>/pid_<pid>/cgroup.freeze}. The process then stops running
 * until something touches one of its providers. The per-app 「应用速冻」 page and its API
 * ({@code IOplusHansFreezeManager.requestFrozenDelay}) need {@code com.oplus.permission.safe.POWER}
 * (signature|privileged), and root does not hold it either, so this shell writes the cgroup file.
 *
 * <p>Freezing is only half of it. When ColourOS actually kills the process, nothing inside this app
 * is left to notice: the notification listener and every provider die with it. This shell is a
 * separate process started by {@code su}, so it survives the kill and starts the service again with
 * {@code am start-foreground-service}, which uid 0 may run regardless of the background-start
 * policy.</p>
 *
 * <p>The shell must not write to a pipe owned by this app. The earlier version read its stdout
 * here, so the moment the process died the next {@code echo} hit a closed pipe and the guard exited
 * with it. Everything now goes to {@code guard.log} in the app's own {@code no_backup} directory.</p>
 *
 * <p>The loop is owned by a flag file rather than by this process. The app creates
 * {@code guard.enable} while it owns the band and deletes it when it hands the band back, so
 * 「恢复官方应用」 and unregistering both stop the guard.</p>
 */
public final class RootFreezeGuard {
    static final long POLL_SECONDS = 15;
    /** Backoff after start attempts that did not bring the process back. */
    static final int[] BACKOFF_SECONDS = {20, 40, 90, 300};
    static final String ENABLE_FLAG = "guard.enable";
    static final String LOCK_FILE = "guard.lock";
    static final String LOG_FILE = "guard.log";
    private static final String BRIDGE = "io.github.huaweiband2oplus.bridge.oppo";
    private static final String SERVICE =
            "io.github.huaweiband2oplus.bridge.oppo.service.BandLiveService";
    private static final Object LOCK = new Object();
    private static boolean started;
    private static Process process;

    private RootFreezeGuard() {}

    /** Absolute path this shell appends its log lines to. */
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
     * The whole guard, one shell script. Fixed package and class names only, so no caller string
     * reaches the shell.
     *
     * <p>Liveness is read from the cgroup directory, not from {@code pidof}: a process name longer
     * than 15 characters is truncated in {@code /proc/<pid>/comm}, and this package name is longer
     * than that, so {@code pidof} would report the running app as absent and start it again
     * forever. An empty {@code uid_<uid>/pid_*} glob means no process holds this uid, which is
     * exactly the condition to act on, and it costs no fork.</p>
     */
    static String guardScript(int uid, String dir) {
        String flag = dir + "/" + ENABLE_FLAG;
        String lock = dir + "/" + LOCK_FILE;
        String log = dir + "/" + LOG_FILE;
        return "GUARD_FLAG='" + flag + "'; GUARD_LOCK='" + lock + "'; GUARD_LOG='" + log + "'; "
                + "GUARD_UID=" + uid + "; "
                // A pid alone is not a guard: after a reboot the lock still holds the pid the shell
                // had in the previous boot, and pids restart from low numbers, so kill -0 would find
                // an unrelated process and this shell would leave the app unguarded for good. The
                // boot id is what makes the recorded pid mean the same thing it meant when written.
                + "GUARD_BOOT=; IFS= read -r GUARD_BOOT 2>/dev/null < /proc/sys/kernel/random/boot_id; "
                // One guard at a time. After a kill this app starts the service again, and the new
                // service would otherwise spawn a second guard over the same uid.
                + "if [ -f \"$GUARD_LOCK\" ]; then "
                + "OLD=; OLD_BOOT=; "
                + "{ IFS= read -r OLD; IFS= read -r OLD_BOOT; } 2>/dev/null < \"$GUARD_LOCK\"; "
                + "if [ -n \"$OLD\" ] && [ \"$OLD_BOOT\" = \"$GUARD_BOOT\" ] && kill -0 \"$OLD\" 2>/dev/null"
                + "; then exit 0; fi; fi; "
                + "echo $$ > \"$GUARD_LOCK\"; echo \"$GUARD_BOOT\" >> \"$GUARD_LOCK\"; "
                + "GUARD_FAIL=0; "
                + "while [ -f \"$GUARD_FLAG\" ]; do "
                + "set -- /sys/fs/cgroup/apps/uid_$GUARD_UID/pid_*/cgroup.freeze; "
                + "GUARD_ALIVE=0; "
                + "for f in \"$@\"; do "
                + "[ -f \"$f\" ] || continue; "
                + "GUARD_ALIVE=1; "
                + "v=; IFS= read -r v 2>/dev/null < \"$f\"; "
                + "if [ \"$v\" = 1 ]; then "
                + "p=${f%/cgroup.freeze}; "
                + "echo 0 2>/dev/null > \"$f\" && echo \"thaw ${p##*/}\" >> \"$GUARD_LOG\"; "
                + "fi; done; "
                + "if [ \"$GUARD_ALIVE\" = 0 ]; then "
                + "echo start >> \"$GUARD_LOG\"; "
                + "if am start-foreground-service --user 0 -n " + BRIDGE + "/" + SERVICE
                + " >/dev/null 2>&1; then "
                + "echo start-sent >> \"$GUARD_LOG\"; GUARD_FAIL=0; "
                // Escalate without arithmetic expansion: $(( )) is not a fork, but the guard keeps
                // to plain expansions so nothing in the script can ever wait on a child.
                + "else "
                + "echo start-failed >> \"$GUARD_LOG\"; "
                + "case $GUARD_FAIL in 0) GUARD_FAIL=1;; 1) GUARD_FAIL=2;; "
                + "2) GUARD_FAIL=3;; *) GUARD_FAIL=4;; esac; fi; "
                + "else GUARD_FAIL=0; fi; "
                + "case $GUARD_FAIL in "
                + "0) sleep " + POLL_SECONDS + ";; "
                + "1) sleep " + BACKOFF_SECONDS[0] + ";; "
                + "2) sleep " + BACKOFF_SECONDS[1] + ";; "
                + "3) sleep " + BACKOFF_SECONDS[2] + ";; "
                + "*) sleep " + BACKOFF_SECONDS[BACKOFF_SECONDS.length - 1] + ";; esac; "
                + "done; "
                + "rm -f \"$GUARD_LOCK\"; "
                + "echo exit >> \"$GUARD_LOG\"";
    }

    /**
     * Creates the flag the shell watches, then starts the shell. Safe to call more than once: a
     * guard that is still running is left alone.
     */
    static void start(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext() == null ? context : context.getApplicationContext();
        File flag = enableFlag(app);
        try {
            if (!flag.exists() && !flag.createNewFile() && !flag.exists()) {
                SessionLog.line(app, "FREEZE_GUARD flag-failed");
                return;
            }
        } catch (Exception failure) {
            SessionLog.line(app, "FREEZE_GUARD flag-failed " + failure.getClass().getSimpleName());
            return;
        }
        int uid = app.getApplicationInfo().uid;
        synchronized (LOCK) {
            if (started && process != null && isAlive(process)) return;
            started = true;
        }
        String script = guardScript(uid, app.getNoBackupFilesDir().getAbsolutePath());
        try {
            // No pipes: the shell must never depend on this process to drain its output.
            // Android's ProcessBuilder.Redirect has no DISCARD, so both streams go to the same
            // guard.log the script appends to. Appending (not truncating) keeps earlier runs.
            Process spawned = new ProcessBuilder("su", "-c", script)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile(app)))
                    .start();
            synchronized (LOCK) { process = spawned; }
            SessionLog.line(app, "FREEZE_GUARD started uid=" + uid);
        } catch (Exception unavailable) {
            synchronized (LOCK) { started = false; process = null; }
            SessionLog.line(app, "FREEZE_GUARD unavailable "
                    + unavailable.getClass().getSimpleName());
        }
    }

    /**
     * Drops the flag so the shell leaves on its next turn. The live shell removes its own lock on
     * exit; when no tracked shell is alive, remove a stale lock here instead. Used when the band is
     * handed back to the official app or unregistered.
     */
    public static void stop(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext() == null ? context : context.getApplicationContext();
        try {
            if (enableFlag(app).delete()) SessionLog.line(app, "FREEZE_GUARD stopping");
        } catch (RuntimeException ignored) { }
        Process running;
        synchronized (LOCK) {
            running = process;
            started = false;
            process = null;
        }
        if (running == null || !isAlive(running)) {
            try {
                if (lockFile(app).delete()) SessionLog.line(app, "FREEZE_GUARD lock-cleared");
            } catch (RuntimeException ignored) { }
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
