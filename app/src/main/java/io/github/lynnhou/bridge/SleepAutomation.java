package io.github.lynnhou.bridge;

import android.app.AlarmManager;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Optional sleep linkage: when the band records a new sleep night, pause media and (only when
 * the user granted Do Not Disturb access) switch the phone to alarms-only. Restored the next
 * morning by a low-frequency alarm. Off by default.
 */
public final class SleepAutomation {
    private static final String TAG = "HuaweiOplusBridge";
    private static final String PREF = "o2o_sleep";
    /** Restore shortly after the band-reported wake time; the alarm is only a backstop. */
    private static final long WAKE_BUFFER_MS = 10L * 60_000L;
    private static final long BACKSTOP_MS = 9L * 3_600_000L;

    private SleepAutomation() {}

    /** Called from HealthBridge after sleep stages are read. */
    public static void onNights(Context context, JSONArray nights) {
        Context app = context.getApplicationContext();
        if (!BridgePrefs.sleepAutomation(app) || nights == null || nights.length() == 0) return;
        long newest = 0, newestWake = 0;
        for (int i = 0; i < nights.length(); i++) {
            JSONObject n = nights.optJSONObject(i);
            if (n == null) continue;
            newest = Math.max(newest, n.optLong("fall"));
            newestWake = Math.max(newestWake, n.optLong("wake"));
        }
        SharedPreferences p = app.getSharedPreferences(PREF, 0);
        if (newest <= 0 || newest == p.getLong("lastNight", 0)) return;
        if (System.currentTimeMillis() - newest > 36L * 3_600_000L) return;
        p.edit().putLong("lastNight", newest).apply();
        // 记住醒来时间，恢复按它调度（而不是固定 9 小时）
        if (newestWake > 0) p.edit().putLong("wakeAt", newestWake).apply();

        PhoneMediaBridge.pause();
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.isNotificationPolicyAccessGranted()) {
                int current = nm.getCurrentInterruptionFilter();
                p.edit().putInt("previousFilter", current).apply();
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS);
                scheduleRestore(app);
                Log.i(TAG, "sleep linkage: DND enabled (wake=" + newestWake + ")");
            }
        } catch (Throwable failure) {
            Log.w(TAG, "sleep DND failed: " + failure);
        }
    }

    private static void scheduleRestore(Context app) {
        try {
            SharedPreferences p = app.getSharedPreferences(PREF, 0);
            long wakeAt = p.getLong("wakeAt", 0);
            long at = wakeAt > 0 ? wakeAt + WAKE_BUFFER_MS : System.currentTimeMillis() + BACKSTOP_MS;
            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(app, RestoreReceiver.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(app, 22, i, flags);
            if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            else am.set(AlarmManager.RTC_WAKEUP, at, pi);
        } catch (Throwable ignored) { }
    }

    /**
     * 醒来后恢复：已过睡眠数据的醒来时间（且当前还在免打扰）→ 立即恢复。
     * 由同步循环定期调用，保证即使闹钟恢复失败，下一次数据同步也会纠正。
     */
    public static void checkRestore(Context context) {
        Context app = context.getApplicationContext();
        SharedPreferences p = app.getSharedPreferences(PREF, 0);
        long wakeAt = p.getLong("wakeAt", 0);
        if (wakeAt <= 0) return;
        if (System.currentTimeMillis() < wakeAt + WAKE_BUFFER_MS) return;
        int previous = p.getInt("previousFilter", -1);
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.isNotificationPolicyAccessGranted()) {
                int current = nm.getCurrentInterruptionFilter();
                // 只在「我们设过免打扰且现在还是免打扰」时恢复，避免动用户手动设置的档位
                if (previous >= 0 && current == NotificationManager.INTERRUPTION_FILTER_ALARMS) {
                    nm.setInterruptionFilter(previous);
                    Log.i(TAG, "sleep linkage: DND restored after wake");
                }
            }
        } catch (Throwable ignored) { }
        p.edit().remove("wakeAt").putLong("lastNight", 0).apply();
    }
    /** Restores the interruption filter the user had before sleep linkage kicked in. */
    public static final class RestoreReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            checkRestore(context);
        }
    }
}
