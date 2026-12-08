package io.github.huaweiband2oplus.bridge.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;

import io.github.huaweiband2oplus.bridge.data.HealthRecord;
import io.github.huaweiband2oplus.bridge.data.HealthRecordStore;
import io.github.huaweiband2oplus.bridge.hook.OHealthDeviceHook;
import io.github.huaweiband2oplus.bridge.protocol.HuaweiBleClient;
import io.github.huaweiband2oplus.bridge.protocol.HuaweiConstants;
import io.github.huaweiband2oplus.bridge.protocol.HuaweiFitnessDataParser;
import io.github.huaweiband2oplus.bridge.protocol.HuaweiPacket;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

/**
 * Foreground service that maintains BLE connection to Huawei Band 9,
 * reads health data, and stores it for OPPO Health import.
 */
public class HuaweiBandService extends Service {
    private static final String TAG = "HuaweiBandService";
    private static final String CHANNEL_ID = "huawei_band_service";
    private static final String PREFS = "huawei_band_service";
    private static final String KEY_DEVICE_MAC = "device_mac";
    private static final String KEY_DEVICE_ID = "device_id";

    private HuaweiBleClient bleClient;
    private HealthRecordStore recordStore;
    private String deviceId;
    private Thread reconnectThread;

    @Override
    public void onCreate() {
        super.onCreate();
        recordStore = HealthRecordStore.get(this);
        createNotificationChannel();
        startForeground(1, buildNotification("华为手环桥接 — 正在连接..."));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String mac = prefs.getString(KEY_DEVICE_MAC, null);
        if (mac != null) {
            deviceId = prefs.getString(KEY_DEVICE_ID, mac);
            connectBand(mac);
        } else {
            // Scan for band
            startScanning();
        }
        return START_STICKY;
    }

    private void startScanning() {
        bleClient = new HuaweiBleClient(this, new HuaweiBleClient.DataCallback() {
            @Override
            public void onPacketReceived(HuaweiPacket packet) {
                handlePacket(packet);
            }

            @Override
            public void onConnected() {
                Log.i(TAG, "Band connected");
                updateNotification("华为手环桥接 — 已连接");
                // Request battery level
                bleClient.requestBatteryLevel();
                // Enable continuous heart rate
                bleClient.enableAutoHeartRate();
                // Request today's step data
                long now = System.currentTimeMillis();
                long dayStart = Instant.now().atZone(ZoneId.systemDefault())
                        .toLocalDate().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
                bleClient.requestStepData(dayStart, now);
            }

            @Override
            public void onDisconnected() {
                Log.i(TAG, "Band disconnected, will retry");
                updateNotification("华为手环桥接 — 连接断开，重连中...");
                scheduleReconnect();
            }

            @Override
            public void onError(String error) {
                Log.e(TAG, "BLE error: " + error);
                updateNotification("华为手环桥接 — 错误: " + error);
            }
        });
        bleClient.startScan();
    }

    private void connectBand(String mac) {
        android.bluetooth.BluetoothAdapter adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        }
        android.bluetooth.BluetoothDevice device = adapter.getRemoteDevice(mac);
        bleClient = new HuaweiBleClient(this, new HuaweiBleClient.DataCallback() {
            @Override
            public void onPacketReceived(HuaweiPacket packet) {
                handlePacket(packet);
            }

            @Override
            public void onConnected() {
                Log.i(TAG, "Band connected (reconnect)");
                updateNotification("华为手环桥接 — 已连接");
                bleClient.requestBatteryLevel();
                bleClient.enableAutoHeartRate();
                long now = System.currentTimeMillis();
                long dayStart = Instant.now().atZone(ZoneId.systemDefault())
                        .toLocalDate().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
                bleClient.requestStepData(dayStart, now);
            }

            @Override
            public void onDisconnected() {
                scheduleReconnect();
            }

            @Override
            public void onError(String error) {
                Log.e(TAG, "BLE error: " + error);
            }
        });
        bleClient.connect(device);
    }

    private void handlePacket(HuaweiPacket packet) {
        if (packet == null) return;

        // Update device snapshot for OPPO Health
        Bundle snapshot = new Bundle();
        snapshot.putString("deviceId", deviceId != null ? deviceId : "unknown");
        snapshot.putString("modelId", "Huawei Band 9");
        OHealthDeviceHook.updateSnapshot(snapshot);

        switch (packet.serviceId) {
            case HuaweiConstants.SERVICE_DEVICE_CONFIG:
                handleDeviceConfig(packet);
                break;
            case HuaweiConstants.SERVICE_FITNESS_DATA:
                handleFitnessData(packet);
                break;
        }
    }

    private void handleDeviceConfig(HuaweiPacket packet) {
        if (packet.commandId == HuaweiConstants.CMD_BATTERY_LEVEL) {
            List<int[]> tlv = HuaweiPacket.parseTLV(packet.payload);
            for (int[] tv : tlv) {
                if (tv[0] == 0x01 && tv.length > 1) {
                    int battery = tv[1];
                    Log.i(TAG, "Band battery: " + battery + "%");
                }
            }
        }
    }

    private void handleFitnessData(HuaweiPacket packet) {
        String timezone = ZoneId.systemDefault().getId();
        long baseTime = System.currentTimeMillis();

        switch (packet.commandId) {
            case HuaweiConstants.CMD_GET_STEP_COUNT:
                // Response with count, then request actual data
                long now = System.currentTimeMillis();
                long dayStart = java.time.LocalDate.now(ZoneId.systemDefault())
                        .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
                bleClient.requestStepData(dayStart, now);
                break;

            case HuaweiConstants.CMD_GET_STEP_DATA:
                List<HealthRecord> stepRecords = HuaweiFitnessDataParser.parseStepData(
                        packet, baseTime, deviceId, timezone);
                for (HealthRecord r : stepRecords) {
                    recordStore.insert(r);
                }
                Log.i(TAG, "Stored " + stepRecords.size() + " step records");
                break;

            case HuaweiConstants.CMD_GET_SLEEP_COUNT:
                bleClient.requestSleepData(baseTime - 86_400_000L, baseTime);
                break;

            default:
                // CMD_GET_SLEEP_DATA (0x0D) shares the same command ID as count
                // We detect it by payload content
                if (packet.commandId == HuaweiConstants.CMD_GET_SLEEP_COUNT && packet.payload != null && packet.payload.length > 0) {
                    List<HealthRecord> sleepRecords = HuaweiFitnessDataParser.parseSleepData(
                            packet, baseTime, deviceId, timezone);
                    for (HealthRecord r : sleepRecords) {
                        recordStore.insert(r);
                    }
                    Log.i(TAG, "Stored " + sleepRecords.size() + " sleep records");
                }
                break;
        }
    }

    private void scheduleReconnect() {
        if (reconnectThread != null) return;
        reconnectThread = new Thread(() -> {
            try {
                Thread.sleep(5000);
            } catch (InterruptedException ignored) {}
            reconnectThread = null;
            SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            String mac = prefs.getString(KEY_DEVICE_MAC, null);
            if (mac != null) {
                connectBand(mac);
            } else {
                startScanning();
            }
        });
        reconnectThread.start();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "华为手环桥接服务", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("华为手环健康数据桥接到 OPPO 健康");
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(String text) {
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("华为手环桥接 OPPO 健康")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(1, buildNotification(text));
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        if (bleClient != null) bleClient.disconnect();
        super.onDestroy();
    }

}
