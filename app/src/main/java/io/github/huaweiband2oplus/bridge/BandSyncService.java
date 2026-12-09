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
    private static final long SCAN_HINT_MS = 45_000L;

    private BandSession session;
    private android.os.Handler hintHandler;
    private long scanStartAt;

    public static boolean isRunning() { return running; }

    @Override public void onCreate() {
        super.onCreate();
        createChannel();
        hintHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        startForeground(NOTIFICATION_ID, notification("正在启动"));
    }

    private void scheduleScanHint() {
        if (hintHandler == null) return;
        hintHandler.removeCallbacksAndMessages(null);
        hintHandler.postDelayed(() -> {
            if (running && session != null && !session.isReady()
                    && System.currentTimeMillis() - scanStartAt >= SCAN_HINT_MS) {
                String hint = "一直搜不到手环：请先打开华为运动健康 → 断开/删除手环，"
                        + "并关闭它的「附近设备」权限，然后回来重试";
                BridgePrefs.setStatus(this, hint);
                notifyStatus(hint);
            }
        }, SCAN_HINT_MS);
    }

    private void cancelScanHint() {
        if (hintHandler != null) hintHandler.removeCallbacksAndMessages(null);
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
                        case "scanning" -> {
                            scanStartAt = System.currentTimeMillis();
                            scheduleScanHint();
                            yield "正在搜索手环…（请确保华为运动健康已断开手环）";
                        }
                        case "auth" -> {
                            cancelScanHint();
                            yield "正在认证（首次请在手环上确认配对）";
                        }
                        case "ready" -> {
                            cancelScanHint();
                            yield "手环已连接，数据同步中";
                        }
                        case "lost" -> "连接断开，正在重连";
                        case "authfail" -> "认证失败，请在手环上确认配对或重新绑定";
                        case "scanfail" -> "蓝牙扫描失败，请检查蓝牙与定位权限";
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
        cancelScanHint();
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
