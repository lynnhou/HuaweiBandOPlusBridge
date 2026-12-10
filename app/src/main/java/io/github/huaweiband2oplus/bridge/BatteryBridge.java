package io.github.huaweiband2oplus.bridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.util.Log;

import io.github.bandbridge.core.proto.packets.Notifications;

/**
 * Two-way battery / charging alerts (WatchLink parity, but without hooking Huawei Health).
 * Phone → band uses the existing notification channel; band → phone is a local notification.
 */
public final class BatteryBridge {
    private static final String TAG = "HuaweiOplusBridge";
    private static final String CHANNEL = "o2o_battery";
    private static final int ID = 2098;
    private static final long COOLDOWN_MS = 60L * 60_000L;

    private BatteryBridge() {}

    /** Register a dynamic receiver for phone battery changes. */
    public static void register(Context context) {
        IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        try {
            if (Build.VERSION.SDK_INT >= 33)
                context.registerReceiver(phoneReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            else context.registerReceiver(phoneReceiver, f);
        } catch (Throwable failure) {
            Log.w(TAG, "battery receiver failed: " + failure);
        }
    }

    public static void unregister(Context context) {
        try { context.unregisterReceiver(phoneReceiver); } catch (Throwable ignored) { }
    }

    private static final android.content.BroadcastReceiver phoneReceiver =
            new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!Intent.ACTION_BATTERY_CHANGED.equals(intent.getAction())) return;
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            int pct = scale > 0 ? Math.round(level * 100f / scale) : -1;
            if (pct < 0) return;
            Context app = context.getApplicationContext();
            android.content.SharedPreferences p = app.getSharedPreferences("o2o_battery", 0);
            long last = p.getLong("phoneAlertAt", 0);
            if (pct >= 95 && plugged > 0 && !"full".equals(p.getString("phoneState", ""))) {
                p.edit().putString("phoneState", "full").putLong("phoneAlertAt", System.currentTimeMillis()).apply();
                toBand(app, "手机已充满", pct + "% · 可以拔掉了");
            } else if (pct <= 15 && plugged == 0 && !"low".equals(p.getString("phoneState", ""))
                    && System.currentTimeMillis() - last > COOLDOWN_MS) {
                p.edit().putString("phoneState", "low").putLong("phoneAlertAt", System.currentTimeMillis()).apply();
                toBand(app, "手机电量低", pct + "% · 记得充电");
            } else if (pct > 25 && plugged > 0) {
                p.edit().putString("phoneState", "").apply();
            } else if (pct > 25 && plugged == 0) {
                p.edit().putString("phoneState", "").apply();
            }
        }
    };

    private static void toBand(Context app, String title, String body) {
        BandSyncService.pushNotification("电量提醒", title, body,
                Notifications.NotificationType.generic);
    }

    /** Called by the service whenever the band reports a new battery level. */
    public static void onBand(Context context, int level) {
        if (level < 0 || level > 100) return;
        Context app = context.getApplicationContext();
        int previous = BridgePrefs.bandBattery(app);
        BridgePrefs.setBandBattery(app, level);
        if (level > 15 || (previous >= 0 && previous <= 15)) return;
        android.content.SharedPreferences p = app.getSharedPreferences("o2o_battery", 0);
        if (System.currentTimeMillis() - p.getLong("bandAlertAt", 0) < COOLDOWN_MS) return;
        p.edit().putLong("bandAlertAt", System.currentTimeMillis()).apply();
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                    nm.createNotificationChannel(new NotificationChannel(CHANNEL, "手环电量",
                            NotificationManager.IMPORTANCE_HIGH));
                }
            }
            Intent open = new Intent(app, MainActivity.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_IMMUTABLE : 0);
            Notification n = new Notification.Builder(app, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_bridge)
                    .setContentTitle("手环电量低")
                    .setContentText("剩余 " + level + "% · 记得充电")
                    .setContentIntent(PendingIntent.getActivity(app, 3, open, flags))
                    .setAutoCancel(true).build();
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(ID, n);
        } catch (Throwable ignored) { }
    }
}
