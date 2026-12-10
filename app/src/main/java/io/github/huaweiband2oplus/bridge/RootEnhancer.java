package io.github.huaweiband2oplus.bridge;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Optional root enhancements for a rooted ColorOS device. Every action is best-effort: a
 * missing / denied {@code su} never affects the normal non-root bridge path.
 *
 * <p>Commands are fixed strings assembled from trusted constants only (our own package name,
 * a fixed APK path, fixed component names). Nothing user-supplied ever reaches a shell.</p>
 */
public final class RootEnhancer {
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final String HUAWEI_HEALTH = "com.huawei.health";
    private static final String OPPO_HEALTH = "com.heytap.health";
    private static final String STARTUP_GRANT =
            "io.github.huaweiband2oplus.bridge.oppo.service.RootStartupGrant";

    private RootEnhancer() {}

    public interface Callback {
        /** Runs on a background thread. */
        void onDone(boolean rootAvailable, List<String> lines);
    }

    public static final class Result {
        public final boolean ok;
        public final String detail;
        Result(boolean ok, String detail) { this.ok = ok; this.detail = detail; }
    }

    /** True when {@code su -c id -u} succeeds and answers 0. Safe to call from any thread. */
    public static boolean available() {
        try {
            Result result = su("id -u", 6);
            // su() returns a Result, not a String. Some su builds prepend a notice to
            // stdout, so only the trailing uid matters. A missing / denied su makes
            // ok false, which simply disables the optional Root actions.
            return result.ok && result.detail.trim().endsWith("0");
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void probeAsync(Callback callback) {
        IO.execute(() -> {
            boolean root = available();
            List<String> lines = new ArrayList<>();
            lines.add(root ? "已获取 Root 权限" : "未获取 Root 权限（可正常使用非 Root 功能）");
            callback.onDone(root, lines);
        });
    }

    /**
     * One-tap setup: runtime permissions, notification access, autostart / associate-start,
     * battery whitelist. Does NOT uninstall Huawei Health (that has its own confirmation).
     */
    public static void setupAsync(Context context, Callback callback) {
        Context app = context.getApplicationContext();
        IO.execute(() -> {
            List<String> lines = new ArrayList<>();
            boolean root = available();
            if (!root) {
                lines.add("未检测到 Root：请在 KernelSU / Magisk 中授予 O2O 后再试");
                callback.onDone(false, lines);
                return;
            }
            String pkg = app.getPackageName();
            run(lines, "运行时权限", su("pm grant " + pkg + " android.permission.BLUETOOTH_CONNECT"
                    + "; pm grant " + pkg + " android.permission.BLUETOOTH_SCAN"
                    + "; pm grant " + pkg + " android.permission.POST_NOTIFICATIONS", 12));
            run(lines, "通知使用权", su("cmd notification allow_listener "
                    + pkg + "/.BridgeNotificationListener", 12));
            run(lines, "通知使用权(兼容)", su("cmd notification allow_listener "
                    + pkg + "/" + pkg + ".BridgeNotificationListener", 12));
            run(lines, "电池优化白名单", su("cmd deviceidle whitelist +" + pkg, 12));
            run(lines, "后台运行", su("cmd appops set " + pkg + " RUN_ANY_IN_BACKGROUND allow", 12));
            // ColorOS refuses to start the bridge from a Health content-provider call unless
            // autostart + associate-start are both allowed. This runs as root via app_process.
            String apk = app.getPackageCodePath();
            String grant = "CLASSPATH=" + apk + " /system/bin/app_process /system/bin "
                    + STARTUP_GRANT + " " + pkg + " " + OPPO_HEALTH;
            run(lines, "自启动 / 关联启动", su(grant, 25));
            lines.add("完成。若设备偏好设置仍显示断开，请点「重启 OPPO 健康」。");
            callback.onDone(true, lines);
        });
    }

    /** Reversible: disable Huawei Health instead of removing it. */
    public static void freezeHuaweiAsync(Callback callback) {
        IO.execute(() -> {
            List<String> lines = new ArrayList<>();
            if (!available()) { lines.add("未检测到 Root"); callback.onDone(false, lines); return; }
            run(lines, "停用华为运动健康", su("pm disable-user --user 0 " + HUAWEI_HEALTH, 15));
            lines.add("已停用（可用「恢复华为运动健康」还原），手环蓝牙现在只由 O2O 独占。");
            callback.onDone(true, lines);
        });
    }

    /** Uninstall Huawei Health but keep its data. Caller MUST show a confirmation first. */
    public static void uninstallHuaweiAsync(Callback callback) {
        IO.execute(() -> {
            List<String> lines = new ArrayList<>();
            if (!available()) { lines.add("未检测到 Root"); callback.onDone(false, lines); return; }
            run(lines, "卸载华为运动健康(保留数据)", su("pm uninstall -k --user 0 " + HUAWEI_HEALTH, 20));
            lines.add("已卸载。手环蓝牙现在只由 O2O 独占，无需再手动断开设备。");
            callback.onDone(true, lines);
        });
    }

    public static void restoreHuaweiAsync(Callback callback) {
        IO.execute(() -> {
            List<String> lines = new ArrayList<>();
            if (!available()) { lines.add("未检测到 Root"); callback.onDone(false, lines); return; }
            run(lines, "恢复华为运动健康", su("pm enable " + HUAWEI_HEALTH, 15));
            callback.onDone(true, lines);
        });
    }

    /**
     * Force-stop OPPO Health so LSPosed re-injects the hooks and every device card / preference
     * page is rebuilt from the fresh provider snapshot. This is the practical fix for
     * "已与设备断开连接" being cached by the host UI.
     */
    public static void restartHealthAsync(Context context, Callback callback) {
        Context app = context.getApplicationContext();
        IO.execute(() -> {
            List<String> lines = new ArrayList<>();
            if (!available()) { lines.add("未检测到 Root"); callback.onDone(false, lines); return; }
            run(lines, "停止 OPPO 健康", su("am force-stop " + OPPO_HEALTH, 12));
            try {
                app.getContentResolver().notifyChange(Uri.parse(
                        "content://io.github.huaweiband2oplus.bridge.oppo.devices/bandDisplay"), null);
            } catch (Throwable ignored) { }
            lines.add("已停止。请重新打开一次 OPPO 健康，设备卡与偏好设置会按最新状态重建。");
            callback.onDone(true, lines);
        });
    }

    /**
     * Concrete device-space fix for 1.2.0: force-stop the Device Space host, notify our
     * card provider URI and emit the three card-refresh broadcasts ColorOS listens for.
     * With Root the host restarts cleanly; without Root the provider notify + broadcasts
     * still run, so the action is useful on every device.
     */
    public static void refreshDeviceCardsAsync(Context context, Callback callback) {
        Context app = context.getApplicationContext();
        IO.execute(() -> {
            List<String> lines = new ArrayList<>();
            boolean root = available();
            if (root) {
                run(lines, "重启设备空间进程", su("am force-stop com.heytap.mydevices", 12));
            } else {
                lines.add("· 未检测到 Root：跳过强制重启，改为直接刷新卡片（同样有效）");
            }
            try {
                app.getContentResolver().notifyChange(Uri.parse(
                        "content://io.github.huaweiband2oplus.bridge.oppo.devices/device_info_table_new"),
                        null);
                lines.add("✓ 已通知 O2O 设备卡 Provider 重新下发手环卡片");
            } catch (Throwable failure) {
                lines.add("· Provider 通知失败：" + failure.getClass().getSimpleName());
            }
            String[] actions = {
                    "oplus.devicecards.action.DEVICE_INFO",
                    "oplus.devicecards.action.REFRESH_DEVICE_INFO",
                    "oplus.devicecards.action.DEVICE_INFO_CHANGED"
            };
            for (String action : actions) {
                try {
                    app.sendBroadcast(new Intent(action).setPackage("com.heytap.mydevices"));
                } catch (Throwable ignored) { }
            }
            lines.add("✓ 已发送 3 个设备卡刷新广播；请重新打开「设备空间」查看手环");
            callback.onDone(root, lines);
        });
    }

    private static void run(List<String> lines, String label, Result result) {
        lines.add((result.ok ? "✓ " : "· ") + label
                + (result.detail.isEmpty() ? "" : " — " + result.detail));
    }

    private static Result su(String command, int timeoutSeconds) {
        Process process = null;
        try {
            process = new ProcessBuilder("su", "-c", "/system/bin/sh -c " + quote(command))
                    .redirectErrorStream(true).start();
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return new Result(false, "超时");
            }
            String text = read(process.getInputStream()).trim();
            return new Result(process.exitValue() == 0, shortDetail(text));
        } catch (Throwable failure) {
            return new Result(false, failure.getClass().getSimpleName());
        } finally {
            if (process != null) process.destroy();
        }
    }

    private static String shortDetail(String text) {
        if (text.isEmpty()) return "";
        String flat = text.replace('\n', ' ').replace('\r', ' ').trim();
        return flat.length() > 90 ? flat.substring(0, 90) + "…" : flat;
    }

    private static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) >= 0) {
            out.write(buf, 0, n);
            if (out.size() > 8192) break;
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** Non-root fallback for the notification-access button. */
    public static void openNotificationSettings(Context context) {
        try {
            context.startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Throwable ignored) { }
    }
}
