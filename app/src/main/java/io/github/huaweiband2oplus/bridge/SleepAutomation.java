package io.github.huaweiband2oplus.bridge;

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
    private static final long RESTORE_MS = 9L * 3_600_000L;

    private SleepAutomation() {}

    /** Called from HealthBridge after sleep stages are read. */
    public static void onNights(Context context, JSONArray nights) {
        Context app = context.getApplicationContext();
        if (!BridgePrefs.sleepAutomation(app) || nights == null || nights.length() == 0) return;
        long newest = 0;
        for (int i = 0; i < nights.length(); i++) {
            JSONObject n = nights.optJSONObject(i);
            if (n != null) newest = Math.max(newest, n.optLong("fall"));
        }
        SharedPreferences p = app.getSharedPreferences(PREF, 0);
        if (newest <= 0 || newest == p.getLong("lastNight", 0)) return;
        if (System.currentTimeMillis() - newest > 36L * 3_600_000L) return;
        p.edit().putLong("lastNight", newest).apply();

        PhoneMediaBridge.pause();
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.isNotificationPolicyAccessGranted()) {
                int current = nm.getCurrentInterruptionFilter();
                p.edit().putInt("previousFilter", current).apply();
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS_ONLY);
                scheduleRestore(app);
                Log.i(TAG, "sleep linkage: DND enabled");
            }
        } catch (Throwable failure) {
            Log.w(TAG, "sleep DND failed: " + failure);
        }
    }

    private static void scheduleRestore(Context app) {
        try {
            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(app, RestoreReceiver.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(app, 22, i, flags);
            long at = System.currentTimeMillis() + RESTORE_MS;
            if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            else am.set(AlarmManager.RTC_WAKEUP, at, pi);
        } catch (Throwable ignored) { }
    }

    /** Restores the interruption filter the user had before sleep linkage kicked in. */
    public static final class RestoreReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            Context app = context.getApplicationContext();
            SharedPreferences p = app.getSharedPreferences(PREF, 0);
            try {
                NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null && nm.isNotificationPolicyAccessGranted())
                    nm.setInterruptionFilter(p.getInt("previousFilter",
                            NotificationManager.INTERRUPTION_FILTER_ALL));
            } catch (Throwable ignored) { }
            p.edit().putLong("lastNight", 0).apply();
        }
    }
}
