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
 * morning by a PERIODIC alarm that re-checks every 30 minutes — independent of band connection.
 */
public final class SleepAutomation {
    private static final String TAG = "HuaweiOplusBridge";
    private static final String PREF = "o2o_sleep";
    private static final long WAKE_BUFFER_MS = 10L * 60_000L;
    private static final long BACKSTOP_MS = 9L * 3_600_000L;
    /** Periodic re-check interval: every 30 minutes until restored. */
    private static final long RECHECK_MS = 30L * 60_000L;

    private SleepAutomation() {}

    /** Called from HealthBridge after sleep stages are read. */
    public static void onNights(Context context, JSONArray nights) {
        Context app = context.getApplicationContext();
        if (!BridgePrefs.sleepAutomation(app) || nights == null || nights.length() == 0) return;
        long newest = 0, newestWake = 0;
        for (int i = 0; i < nights.length(); i++) {
            JSONObject n = nights.optJSONObject(i);
            if (n == null) continue;
            // 午睡不算：TruSleep 会把白天小憩也当一段「睡眠」上报，午睡结束 10 分钟内
            // 一同步就会被误判为「还在睡」，白天给用户开免打扰（12-21 实测发生）。
            if (n.optBoolean("nap")) continue;
            long fall = n.optLong("fall");
            if (fall > newest) { newest = fall; newestWake = n.optLong("wake"); }   // pair fall/wake per night
        }
        SharedPreferences p = app.getSharedPreferences(PREF, 0);
        if (newest <= 0 || newest == p.getLong("lastNight", 0)) return;
        if (System.currentTimeMillis() - newest > 36L * 3_600_000L) return;
        p.edit().putLong("lastNight", newest).apply();
        if (newestWake > 0) p.edit().putLong("wakeAt", newestWake).apply();

        // Gate: enable DND only while still inside the sleep window. A night first detected
        // AFTER it ended (nap synced after waking, band reconnected in the morning) must
        // not switch DND on retroactively — that was the "醒来反而开了免打扰" bug.
        if (newestWake > 0 && System.currentTimeMillis() > newestWake + WAKE_BUFFER_MS) {
            Log.i(TAG, "sleep linkage | night already ended (wake=" + newestWake + "), skip DND");
            SyncLog.append(app, "sleep", "入睡联动 · 该晚睡眠已结束，不开免打扰");
            return;
        }

        PhoneMediaBridge.pause();
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.isNotificationPolicyAccessGranted()) {
                int current = nm.getCurrentInterruptionFilter();
                p.edit().putInt("previousFilter", current).apply();
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS);
                schedulePeriodicCheck(app);
                Log.i(TAG, "sleep linkage: DND enabled (wake=" + newestWake + ")");
                SyncLog.append(app, "sleep", "入睡联动 · 免打扰已开启（夜间，醒后自动恢复）");
            }
        } catch (Throwable failure) {
            Log.w(TAG, "sleep DND failed: " + failure);
        }
    }

    /**
     * Schedule a periodic 30-minute check. The receiver re-checks whether we're past wake time
     * and still in DND → restore. If not yet past wake time, reschedule for another 30 minutes.
     * This works even when the band is disconnected.
     */
    private static void schedulePeriodicCheck(Context app) {
        try {
            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(app, RestoreReceiver.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(app, 22, i, flags);
            long at = System.currentTimeMillis() + RECHECK_MS;
            if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            else am.set(AlarmManager.RTC_WAKEUP, at, pi);
        } catch (Throwable ignored) { }
    }

    /**
     * 醒来后恢复：已过睡眠数据的醒来时间（且当前还在免打扰）→ 立即恢复。
     * 由周期闹钟每 30 分钟触发，不依赖手环连接状态。
     */
    public static void checkRestore(Context context) {
        Context app = context.getApplicationContext();
        SharedPreferences p = app.getSharedPreferences(PREF, 0);
        long wakeAt = p.getLong("wakeAt", 0);
        if (wakeAt <= 0) return;
        if (System.currentTimeMillis() < wakeAt + WAKE_BUFFER_MS) {
            // 还没到醒来时间，30 分钟后再查
            schedulePeriodicCheck(app);
            return;
        }
        int previous = p.getInt("previousFilter", -1);
        boolean restored = false;
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.isNotificationPolicyAccessGranted()) {
                int current = nm.getCurrentInterruptionFilter();
                if (previous >= 0 && current == NotificationManager.INTERRUPTION_FILTER_ALARMS) {
                    nm.setInterruptionFilter(previous);
                    restored = true;
                    Log.i(TAG, "sleep linkage: DND restored after wake");
                    SyncLog.append(app, "sleep", "入睡联动 · 免打扰已恢复");
                }
            }
        } catch (Throwable ignored) { }
        // 不清除 lastNight：同一晚数据不应反复触发免打扰（否则循环：触发→恢复→再触发）
        p.edit().remove("wakeAt").apply();
        if (!restored) {
            // 恢复失败（如权限被撤），30 分钟后再试
            schedulePeriodicCheck(app);
        }
    }

    /** Periodic restore receiver: fires every 30 min until DND is restored. */
    public static final class RestoreReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            checkRestore(context);
        }
    }
}
