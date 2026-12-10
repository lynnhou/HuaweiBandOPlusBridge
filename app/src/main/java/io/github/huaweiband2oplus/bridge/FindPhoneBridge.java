package io.github.huaweiband2oplus.bridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;

/** Band's "find phone" button → ring + vibrate the handset. WatchLink parity feature. */
public final class FindPhoneBridge {
    private static final String CHANNEL = "o2o_find_phone";
    private static final String ACTION_STOP = "io.github.huaweiband2oplus.bridge.FIND_PHONE_STOP";
    private static final int ID = 2099;
    private static final long AUTO_STOP_MS = 45_000L;
    private static final Handler main = new Handler(Looper.getMainLooper());

    private static volatile Ringtone ringtone;
    private static volatile Vibrator vibrator;
    private static Runnable stopper;

    private FindPhoneBridge() {}

    public static void start(Context context) {
        Context app = context.getApplicationContext();
        main.post(() -> {
            stop(app);
            createChannel(app);
            try {
                Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
                if (uri == null) uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
                if (uri != null) {
                    ringtone = RingtoneManager.getRingtone(app, uri);
                    if (ringtone != null) ringtone.play();
                }
            } catch (Throwable ignored) { }
            try {
                vibrator = (Vibrator) app.getSystemService(Context.VIBRATOR_SERVICE);
                if (vibrator != null && vibrator.hasVibrator()) {
                    long[] pattern = {0, 700, 350, 700, 350, 1200};
                    if (Build.VERSION.SDK_INT >= 26)
                        vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0));
                    else vibrator.vibrate(pattern, 0);
                }
            } catch (Throwable ignored) { }

            Intent stop = new Intent(app, StopReceiver.class).setAction(ACTION_STOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(app, 1, stop, flags);
            Intent open = new Intent(app, MainActivity.class);
            PendingIntent oi = PendingIntent.getActivity(app, 2, open, flags);
            Notification n = new Notification.Builder(app, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_bridge)
                    .setContentTitle("手环正在找手机")
                    .setContentText("点击停止响铃")
                    .setContentIntent(oi)
                    .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", pi)
                    .setOngoing(true).setAutoCancel(false)
                    .setCategory(Notification.CATEGORY_ALARM)
                    .setPriority(Notification.PRIORITY_MAX)
                    .build();
            try {
                NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(ID, n);
            } catch (Throwable ignored) { }
            stopper = () -> stop(app);
            main.postDelayed(stopper, AUTO_STOP_MS);
        });
    }

    public static void stop(Context context) {
        Context app = context == null ? null : context.getApplicationContext();
        main.removeCallbacks(stopper);
        stopper = null;
        Ringtone r = ringtone;
        if (r != null) { try { r.stop(); } catch (Throwable ignored) { } ringtone = null; }
        Vibrator v = vibrator;
        if (v != null) { try { v.cancel(); } catch (Throwable ignored) { } vibrator = null; }
        if (app != null) {
            try {
                NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(ID);
            } catch (Throwable ignored) { }
        }
    }

    private static void createChannel(Context app) {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL, "找手机", NotificationManager.IMPORTANCE_HIGH);
            ch.enableVibration(true);
            if (nm != null) nm.createNotificationChannel(ch);
        } catch (Throwable ignored) { }
    }

    /** Manifest receiver so the notification action works even if the app process is backgrounded. */
    public static final class StopReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) { stop(context); }
    }
}
