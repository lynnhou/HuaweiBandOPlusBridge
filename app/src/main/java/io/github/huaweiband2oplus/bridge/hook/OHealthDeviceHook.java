package io.github.huaweiband2oplus.bridge.hook;

import android.content.Context;
import android.os.Bundle;

import java.lang.reflect.Method;

/**
 * Hooks into OPPO Health device management to register Huawei Band as a device.
 * Provides device card data for the device center.
 */
public final class OHealthDeviceHook {
    private static Bundle registeredSnapshot;

    public static void install(String pkg, ClassLoader loader) {
        // Hook into device list to add our band
        try {
            Class<?> deviceClass = Class.forName(
                    "com.heytap.health.device.DeviceManager", false, loader);
            log("DEVICE_MANAGER_FOUND");
        } catch (Throwable t) {
            log("DEVICE_MANAGER_NOT_FOUND");
        }
    }

    public static Bundle registeredSnapshot() {
        return registeredSnapshot;
    }

    public static void updateSnapshot(Bundle snapshot) {
        registeredSnapshot = snapshot;
    }

    public static String healthId(String queuedId) {
        // Map our internal device ID to OPPO Health's device unique ID format
        if (queuedId == null) return "";
        return "huawei_band_" + queuedId;
    }

    private static void log(String msg) {
        android.util.Log.i("HuaweiBandOPlus", "DEVICE_HOOK: " + msg);
    }

    public static void traceLine(Context context, String line) {
        log(line);
    }
}
