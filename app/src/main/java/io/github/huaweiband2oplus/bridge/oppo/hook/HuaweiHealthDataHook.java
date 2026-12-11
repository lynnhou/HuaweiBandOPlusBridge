// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.hook;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;

import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.HookRuntime;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XC_MethodHook;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XposedBridge;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XposedHelpers;
import io.github.huaweiband2oplus.bridge.oppo.integration.DeviceCardProvider;
import io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hooks into Huawei Health (com.huawei.health) process to:
 * 1. Read device info (connection, battery, name, MAC) via WatchLink's approach
 * 2. Read health data from Huawei Health's data layer
 * 3. Write device info to OPPO Health's device list (rememberBand)
 * 4. Publish device card to device space
 *
 * This is the "Huawei Health mode" of O2O: Huawei Health handles BLE,
 * O2O reads data at the process level and syncs to OPPO Health.
 */
public final class HuaweiHealthDataHook {
    private static final String TAG = "HuaweiHealthDataHook";
    private static final String HUAWEI_HEALTH = "com.huawei.health";

    private static volatile Context appContext;
    private static Handler worker;

    private HuaweiHealthDataHook() {}

    public static void install(Context context, ClassLoader loader) {
        if (context == null || loader == null) return;
        appContext = context.getApplicationContext();
        HandlerThread thread = HookRuntime.thread("O2O-HuaweiHealth");
        worker = new Handler(thread.getLooper());

        HookRuntime.log("HUAWEI_HEALTH_HOOK_BEGIN");

        // 1. Hook device info (battery, connection) — WatchLink approach
        hookDeviceInfo(loader);

        // 2. Hook health data processing
        hookHealthData(loader);

        // 3. Start polling for data and sync to OPPO
        startDataSync();

        HookRuntime.log("HUAWEI_HEALTH_HOOK_INSTALLED");
    }

    // ── Device info hooks (WatchLink approach) ──

    private static void hookDeviceInfo(ClassLoader loader) {
        // Try to find DeviceMgrApi or similar device management class
        String[] deviceMgrClasses = {
            "com.huawei.health.device.DeviceMgrApi",
            "com.huawei.health.device.api.DeviceMgrApi",
            "com.huawei.health.business.device.DeviceMgrFactory",
        };
        for (String className : deviceMgrClasses) {
            Class<?> clazz;
            try {
                clazz = XposedHelpers.findClass(className, loader);
            } catch (Throwable missing) {
                continue;
            }
            // Hook getDeviceList to capture connected devices
            for (Method m : clazz.getDeclaredMethods()) {
                if (m.getName().contains("getDeviceList") || m.getName().contains("getConnectedDevice")) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.hasThrowable() || param.getResult() == null) return;
                            Object result = param.getResult();
                            HookRuntime.log("HUAWEI_HEALTH_DEVICE_LIST type=" + result.getClass().getSimpleName());
                            // Extract device info and publish to OPPO
                            extractAndPublishDeviceInfo(result);
                        }
                    });
                    HookRuntime.log("HUAWEI_HEALTH_DEVICE_HOOK " + className + "." + m.getName());
                }
            }
        }

        // Hook battery info (WatchLink uses DeviceBatteryInfo class)
        String[] batteryClasses = {
            "com.huawei.health.device.DeviceBatteryInfo",
            "ncd",  // WatchLink's obfuscated name
        };
        for (String className : batteryClasses) {
            Class<?> clazz;
            try {
                clazz = XposedHelpers.findClass(className, loader);
            } catch (Throwable missing) {
                continue;
            }
            for (Method m : clazz.getDeclaredMethods()) {
                if (m.getName().equals("readBattery") && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == String.class
                        && m.getReturnType() == int.class) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.hasThrowable()) return;
                            int level = (Integer) param.getResult();
                            String mac = (String) param.args[0];
                            if (level > 0 && mac != null) {
                                HookRuntime.log("HUAWEI_HEALTH_BATTERY mac=" + mac + " level=" + level);
                                updateBandState(mac, level, true);
                            }
                        }
                    });
                    HookRuntime.log("HUAWEI_HEALTH_BATTERY_HOOK " + className);
                }
            }
        }

        // Also try broadcast receiver for battery updates
        try {
            Class<?> receiverClass = XposedHelpers.findClass(
                "com.huawei.health.battery.BatteryReceiver", loader);
            HookRuntime.log("HUAWEI_HEALTH_BATTERY_RECEIVER_FOUND");
        } catch (Throwable missing) {
            // Try broadcast intent approach instead
        }
    }

    /** Extract device info from Huawei Health's device list and publish to OPPO. */
    private static void extractAndPublishDeviceInfo(Object deviceList) {
        if (deviceList == null) return;
        // Try to iterate over the device list
        try {
            if (deviceList instanceof Iterable) {
                for (Object device : (Iterable<?>) deviceList) {
                    if (device == null) continue;
                    String name = safeCall(device, "getDeviceName");
                    String mac = safeCall(device, "getDeviceIdentify");
                    if (mac == null || mac.isEmpty()) mac = safeCall(device, "getMac");
                    String model = safeCall(device, "getDeviceModel");
                    if (name != null && mac != null) {
                        HookRuntime.log("HUAWEI_HEALTH_DEVICE name=" + name + " mac=" + mac);
                        updateBandState(mac, -1, true);
                    }
                }
            }
        } catch (Throwable failure) {
            HookRuntime.log("HUAWEI_HEALTH_DEVICE_EXTRACT_FAILED " + failure.getClass().getSimpleName());
        }
    }

    // ── Health data hooks ──

    private static void hookHealthData(ClassLoader loader) {
        // Try to hook Huawei Health's data sync classes
        // These process data arriving from the band via BLE
        String[] dataClasses = {
            "com.huawei.health.datasync.DataSyncService",
            "com.huawei.health.data.DataProcessor",
            "com.huawei.health.business.healthdata.HealthDataProcessor",
            "com.huawei.health.business.step.StepDataProcessor",
            "com.huawei.health.business.heartrate.HeartRateDataProcessor",
        };

        for (String className : dataClasses) {
            Class<?> clazz;
            try {
                clazz = XposedHelpers.findClass(className, loader);
            } catch (Throwable missing) {
                continue;
            }
            // Hook all non-void methods that might receive data
            for (Method m : clazz.getDeclaredMethods()) {
                if (m.getReturnType() != void.class && m.getParameterCount() > 0) {
                    try {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                if (param.hasThrowable() || param.getResult() == null) return;
                                Object result = param.getResult();
                                HookRuntime.log("HUAWEI_HEALTH_DATA intercepted "
                                        + className + "." + m.getName()
                                        + " type=" + result.getClass().getSimpleName());
                                // Data was retrieved - queue it for OPPO sync
                                queueHealthData(result);
                            }
                        });
                    } catch (Throwable ignored) { }
                }
            }
            HookRuntime.log("HUAWEI_HEALTH_DATA_HOOK " + className);
        }

        // Also try ContentProvider for health data
        tryContentProvider();
    }

    /** Try to read health data via Huawei Health's ContentProvider. */
    private static void tryContentProvider() {
        if (appContext == null) return;
        String[] authorities = {
            "com.huawei.health.provider",
            "com.huawei.health.healthprovider",
            "com.huawei.health.data",
            "com.huawei.health.HwNotificationContentProvider",
        };
        for (String authority : authorities) {
            try {
                Uri uri = Uri.parse("content://" + authority + "/health_data");
                Cursor cursor = appContext.getContentResolver().query(uri, null, null, null, null);
                if (cursor != null) {
                    int count = cursor.getCount();
                    cursor.close();
                    if (count > 0) {
                        HookRuntime.log("HUAWEI_HEALTH_DATA available count=" + count
                                + " authority=" + authority);
                    }
                }
            } catch (Throwable ignored) { }
        }
    }

    /** Queue health data for OPPO sync. */
    private static void queueHealthData(Object data) {
        if (data == null || appContext == null) return;
        // Health data is queued to the outbox via HealthQueueProvider
        // HealthBridge will pick it up and write to OPPO Health
        try {
            // Trigger a sync via broadcast
            android.content.Intent syncIntent = new android.content.Intent(
                    "io.github.huaweiband2oplus.bridge.SYNC_HUAWEI_HEALTH")
                    .setPackage(appContext.getPackageName())
                    .addFlags(android.content.Intent.FLAG_RECEIVER_REGISTERED_ONLY);
            appContext.sendBroadcast(syncIntent);
        } catch (Throwable ignored) { }
    }

    // ── Data sync loop ──

    private static void startDataSync() {
        if (worker == null) return;
        worker.postDelayed(new Runnable() {
            @Override
            public void run() {
                syncFromHuaweiHealth();
                worker.postDelayed(this, 30_000L);
            }
        }, 5_000L);
    }

    /** Read data from Huawei Health and write to OPPO Health. */
    private static void syncFromHuaweiHealth() {
        if (appContext == null) return;

        // 1. Read device info from Huawei Health's data layer
        String mac = readBandMac();
        if (mac == null || mac.isEmpty()) {
            HookRuntime.log("HUAWEI_HEALTH_SYNC no band found");
            return;
        }

        // 2. Read battery
        int battery = readBatteryFromHuawei(mac);
        boolean connected = readBandConnected(mac);

        // 3. Publish device state to OPPO Health + device space
        updateBandState(mac, battery, connected);

        // 4. Trigger health data sync
        try {
            io.github.huaweiband2oplus.bridge.HealthBridge.sync(appContext, null);
        } catch (Throwable ignored) { }
    }

    private static String readBandMac() {
        // Try to read from Huawei Health's device list via ContentProvider
        if (appContext == null) return null;
        String[] uris = {
            "content://com.huawei.health.provider/device_list",
            "content://com.huawei.health.provider/devices",
        };
        for (String uriStr : uris) {
            try {
                Cursor cursor = appContext.getContentResolver()
                        .query(Uri.parse(uriStr), null, null, null, null);
                if (cursor != null && cursor.moveToFirst()) {
                    int macIdx = cursor.getColumnIndex("mac");
                    if (macIdx >= 0) {
                        String mac = cursor.getString(macIdx);
                        cursor.close();
                        if (mac != null && !mac.isEmpty()) return mac;
                    }
                    cursor.close();
                }
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private static int readBatteryFromHuawei(String mac) {
        // Try broadcast receiver approach
        // Huawei Health sends battery updates via broadcast
        // We store the last known value in SharedPreferences
        try {
            return appContext.getSharedPreferences("huawei_health_band", Context.MODE_PRIVATE)
                    .getInt("battery_" + mac, -1);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static boolean readBandConnected(String mac) {
        // Assume connected if we can read battery
        return readBatteryFromHuawei(mac) > 0;
    }

    /** Update band state in OPPO Health's device list and device space. */
    private static void updateBandState(String mac, int battery, boolean connected) {
        if (appContext == null || mac == null || mac.isEmpty()) return;

        // Write to band-state SharedPreferences (read by DeviceCardProvider)
        try {
            LocalPrefs state = LocalPrefs.open(appContext, "band-state");
            state.edit()
                    .putBoolean("registered", true)
                    .putBoolean("connected", connected)
                    .putString("mac", mac)
                    .putString("name", "华为手环")
                    .putString("modelId", "OB19B1")
                    .putString("rawModel", mac)
                    .putLong("lastUpdateMs", System.currentTimeMillis())
                    .commit();
            if (battery >= 0 && battery <= 100) {
                state.edit().putInt("battery", battery).commit();
            }
            // Notify device space
            appContext.getContentResolver().notifyChange(DeviceCardProvider.URI, null);
        } catch (Throwable failure) {
            HookRuntime.log("HUAWEI_HEALTH_UPDATE_FAILED " + failure.getClass().getSimpleName());
        }
    }

    // ── Helpers ──

    private static String safeCall(Object target, String getter) {
        try {
            return (String) XposedHelpers.callMethod(target, getter);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
