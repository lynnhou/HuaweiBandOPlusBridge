package io.github.huaweiband2oplus.bridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import io.github.bandbridge.core.BandSession;

/** Foreground owner of the BLE session. bandcore handles scan, HiChain auth and minute sync. */
public final class BandSyncService extends Service {
    private static final String TAG = "HuaweiOplusBridge";
    public static final String ACTION_START = "io.github.huaweiband2oplus.bridge.START";
    public static final String ACTION_STOP = "io.github.huaweiband2oplus.bridge.STOP";
    private static final int NOTIFICATION_ID = 2026;
    private static final String CHANNEL = "band_bridge";
    private static volatile boolean running;

    private BandSession session;

    public static boolean isRunning() { return running; }

    @Override public void onCreate() {
        super.onCreate();
        createChannel();
        startForeground(NOTIFICATION_ID, notification("正在启动"));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (session != null) return START_STICKY;
        running = true;
        try {
            session = new BandSession(getApplicationContext(), new BandSession.Hooks() {
                @Override public void onState(String state) {
                    String label = switch (state) {
                        case "scanning" -> "正在搜索手环";
                        case "auth" -> "正在认证（首次请在手环上确认）";
                        case "ready" -> "手环已连接";
                        case "lost" -> "连接断开，正在重连";
                        case "authfail" -> "认证失败，请重新配对";
                        case "off" -> "已停止";
                        default -> state;
                    };
                    BridgePrefs.setStatus(BandSyncService.this, label);
                    notifyStatus(label);
                }

                @Override public void onData(int newSamples) {
                    HealthBridge.sync(BandSyncService.this, session);
                }
            });
            session.start();
            notifyStatus("正在搜索手环");
        } catch (Throwable failure) {
            Log.e(TAG, "session start failed", failure);
            BridgePrefs.setStatus(this, "启动失败：" + failure.getClass().getSimpleName());
            stopSelf();
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        running = false;
        if (session != null) {
            try { session.stop(); } catch (Throwable ignored) { }
            session = null;
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL, "手环桥接", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("华为手环与 OPPO 健康同步状态");
        manager.createNotificationChannel(channel);
    }

    private void notifyStatus(String text) {
        try { startForeground(NOTIFICATION_ID, notification(text)); } catch (Throwable ignored) { }
    }

    private Notification notification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return builder.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("华为手环 → OPPO 健康")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }
}
