// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.hook;

import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Bundle;

import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.HookRuntime;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XC_MethodHook;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XposedBridge;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XposedHelpers;
import io.github.huaweiband2oplus.bridge.oppo.HostIdentity;
import io.github.huaweiband2oplus.bridge.oppo.integration.DeviceCardProvider;
import io.github.huaweiband2oplus.bridge.oppo.data.BandCatalog;
import io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Hooks the ColorOS device-space process (com.heytap.mydevices) and injects our Huawei band
 * card directly into the device list, bypassing the ContentProvider mechanism that ColorOS 17
 * sometimes fails to query.
 *
 * <p>This mirrors the approach used by the WatchLink project: hook the device-space process
 * and inject the band into its internal data flow. The ContentProvider (DeviceCardProvider)
 * remains as a fallback for builds that do query it.</p>
 *
 * <p>The hook tries several known class/method patterns in com.heytap.mydevices. Missing
 * anchors are logged and skipped — the device space keeps its old behaviour for that
 * particular page.</p>
 */
public final class MyDevicesSpaceHook {
    private static final String HOST = "com.heytap.mydevices";

    private static volatile Bundle snapshot;
    private static Handler worker;
    private static Handler main;

    private MyDevicesSpaceHook() {}

    public static void install(Context context, ClassLoader loader) {
        if (context == null || loader == null) return;
        String processName = android.app.Application.getProcessName();
        if (!HOST.equals(processName)) return;
        main = HookRuntime.main();
        HandlerThread thread = HookRuntime.thread("O2O-MyDevicesHook");
        worker = new Handler(thread.getLooper());

        // Start polling the bridge provider for band state
        observeSnapshots(context, loader);

        // Try to hook the device list and inject our band card
        attempt("MYDEVICES_LIST_HOOK_UNAVAILABLE", () -> hookDeviceList(loader));
        attempt("MYDEVICES_REFRESH_HOOK_UNAVAILABLE", () -> hookRefresh(loader));
    }

    /** One optional hook. A missing anchor lands in the framework log. */
    private static void attempt(String token, HookRuntime.ThrowingRunnable body) {
        try {
            body.run();
            HookRuntime.log(token.replace("_UNAVAILABLE", "_INSTALLED"));
        } catch (Throwable failure) {
            HookRuntime.log(token, failure);
        }
    }

    /**
     * Hook the device list method in the MyDevices process. We look for a method that takes
     * (List, List, String) or (String, List, List) — the same signature pattern that
     * OHealthDeviceHook uses for the Health process. When found, we inject our band card
     * into the first List argument.
     */
    private static void hookDeviceList(ClassLoader loader) throws Exception {
        // Try known controller class names (from WatchLink reverse engineering)
        String[] controllerClasses = {
            "com.heytap.mydevices.device.tab.controller.DeviceTabAdapterController",
            "com.heytap.mydevices.device.tab.DeviceTabController",
            "com.heytap.mydevices.device.manager.DeviceManager",
            "com.oplus.mydevices.device.DeviceListController",
        };

        for (String className : controllerClasses) {
            Class<?> controller;
            try {
                controller = XposedHelpers.findClass(className, loader);
            } catch (Throwable missing) {
                continue;
            }

            // Find a method that takes (List, List, String) or (String, List, List)
            for (Method method : allMethods(controller)) {
                Class<?>[] params = method.getParameterTypes();
                int listIndex = -1;
                if (params.length == 3
                        && params[0] == List.class && params[1] == List.class
                        && params[2] == String.class) {
                    listIndex = 0;
                } else if (params.length == 3
                        && params[0] == String.class && params[1] == List.class
                        && params[2] == List.class) {
                    listIndex = 1;
                }
                if (listIndex < 0) continue;

                final int idx = listIndex;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Bundle shown = snapshot;
                        if (shown == null || !shown.getBoolean("registered", false)) return;
                        if (param.args.length <= idx || !(param.args[idx] instanceof List<?> current)) return;
                        try {
                            Object info = deviceInfo(loader, shown);
                            if (info == null) return;
                            @SuppressWarnings("unchecked")
                            List<Object> list = (List<Object>) param.args[idx];
                            // Only add if not already present
                            for (Object item : list) {
                                if (matchesRow(loader, item, shown)) return;
                            }
                            list.add(info);
                            HookRuntime.log("MYDEVICES_BAND_INJECTED");
                        } catch (Throwable failure) {
                            HookRuntime.log("MYDEVICES_INJECT_FAIL "
                                    + failure.getClass().getSimpleName());
                        }
                    }
                });
                HookRuntime.log("MYDEVICES_LIST_HOOK_INSTALLED " + className + "." + method.getName());
                return;
            }
        }
        // If no known class found, try scanning for any method with (List, List, String) signature
        hookGenericList(loader);
    }

    /** Fallback: scan all classes for a method matching (List, List, String). */
    private static void hookGenericList(ClassLoader loader) throws Exception {
        // Try common device list method patterns
        String[] candidates = {
            "getDeviceList", "loadDevices", "refreshDevices",
            "queryDevices", "getAllDevices", "fetchDevices"
        };
        for (String methodName : candidates) {
            try {
                Class<?> clazz = XposedHelpers.findClass(
                    "com.heytap.mydevices.device.tab.DeviceTabFragment", loader);
                Method method = clazz.getDeclaredMethod(methodName, List.class, List.class, String.class);
                final int idx = 0;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Bundle shown = snapshot;
                        if (shown == null || !shown.getBoolean("registered", false)) return;
                        if (param.args.length <= idx || !(param.args[idx] instanceof List<?> current)) return;
                        try {
                            Object info = deviceInfo(loader, shown);
                            if (info == null) return;
                            @SuppressWarnings("unchecked")
                            List<Object> list = (List<Object>) param.args[idx];
                            for (Object item : list) {
                                if (matchesRow(loader, item, shown)) return;
                            }
                            list.add(info);
                        } catch (Throwable ignored) { }
                    }
                });
                HookRuntime.log("MYDEVICES_LIST_HOOK_INSTALLED generic " + methodName);
                return;
            } catch (Throwable missing) { }
        }
        throw new NoSuchMethodException("DEVICE_LIST");
    }

    private static void hookRefresh(ClassLoader loader) throws Exception {
        // Hook the refresh method to re-inject after a device list clear
        String[] controllerClasses = {
            "com.heytap.mydevices.device.tab.controller.DeviceTabAdapterController",
            "com.heytap.mydevices.device.tab.DeviceTabController",
        };
        for (String className : controllerClasses) {
            Class<?> controller;
            try {
                controller = XposedHelpers.findClass(className, loader);
            } catch (Throwable missing) {
                continue;
            }
            for (Method method : allMethods(controller)) {
                if (method.getParameterCount() == 0
                        && method.getReturnType() == void.class
                        && (method.getName().contains("refresh")
                            || method.getName().contains("load")
                            || method.getName().contains("init"))) {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Bundle shown = snapshot;
                            if (shown == null || !shown.getBoolean("registered", false)) return;
                            HookRuntime.log("MYDEVICES_REFRESH_NOTIFIED");
                        }
                    });
                    HookRuntime.log("MYDEVICES_REFRESH_HOOK_INSTALLED " + method.getName());
                    return;
                }
            }
        }
    }

    private static List<Method> allMethods(Class<?> type) {
        ArrayList<Method> all = new ArrayList<>();
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) all.add(method);
        }
        return all;
    }

    /** Build a UserDeviceInfo-like object for the device space. */
    private static Object deviceInfo(ClassLoader loader, Bundle shown) throws Exception {
        // Try the known info class from the Health process (same class may exist in MyDevices)
        Class<?> infoClass = null;
        String[] infoNames = {
            "com.heytap.health.devicemanager.processor.bean.UserDeviceInfo",
            "com.heytap.mydevices.device.bean.UserDeviceInfo",
            "com.heytap.mydevices.device.bean.DeviceInfo",
            "com.oplus.mydevices.sdk.DeviceInfo",
        };
        for (String name : infoNames) {
            try {
                infoClass = XposedHelpers.findClass(name, loader);
                break;
            } catch (Throwable missing) { }
        }
        if (infoClass == null) {
            // Try WearableDevice wrapper
            String[] wearableNames = {
                "com.heytap.health.device.tab.bean.WearableDevice",
                "com.heytap.mydevices.device.bean.WearableDevice",
            };
            for (String name : wearableNames) {
                try {
                    Class<?> wearable = XposedHelpers.findClass(name, loader);
                    Object info = XposedHelpers.newInstance(infoClass != null ? infoClass : findAnyBean(loader));
                    if (info == null) return null;
                    fillInfo(info, shown);
                    return XposedHelpers.newInstance(wearable, info);
                } catch (Throwable missing) { }
            }
            return null;
        }

        Object info = XposedHelpers.newInstance(infoClass);
        fillInfo(info, shown);
        return info;
    }

    private static Class<?> findAnyBean(ClassLoader loader) {
        String[] names = {
            "com.heytap.health.devicemanager.processor.bean.UserDeviceInfo",
            "com.heytap.mydevices.device.bean.UserDeviceInfo",
            "com.heytap.mydevices.device.bean.DeviceInfo",
        };
        for (String name : names) {
            try {
                return XposedHelpers.findClass(name, loader);
            } catch (Throwable missing) { }
        }
        return null;
    }

    private static void fillInfo(Object info, Bundle shown) {
        String mac = shown.getString("mac", "");
        String deviceId = shown.getString("deviceId", "");
        String name = shown.getString("name", "华为穿戴设备");
        try { XposedHelpers.callMethod(info, "setMac", mac); } catch (Throwable ignored) { }
        try { XposedHelpers.callMethod(info, "setDeviceUniqueId", mac.isEmpty() ? deviceId : mac); } catch (Throwable ignored) { }
        try { XposedHelpers.callMethod(info, "setModel", "OB19B1"); } catch (Throwable ignored) { }
        try { XposedHelpers.callMethod(info, "setDeviceType", 2); } catch (Throwable ignored) { }
        try { XposedHelpers.callMethod(info, "setManufacturer", "OPPO"); } catch (Throwable ignored) { }
        try { XposedHelpers.callMethod(info, "setDeviceName", name); } catch (Throwable ignored) { }
        int battery = shown.getInt("battery", -1);
        try { XposedHelpers.callMethod(info, "setCapacityPercent", battery >= 0 && battery <= 100 ? battery : -1); } catch (Throwable ignored) { }
        try { XposedHelpers.callMethod(info, "setConnectionState", shown.getBoolean("connected") ? 102 : 103); } catch (Throwable ignored) { }
        try { XposedHelpers.callMethod(info, "setBleMac", mac); } catch (Throwable ignored) { }
    }

    /** Check if a row in the device list already matches our band. */
    private static boolean matchesRow(ClassLoader loader, Object row, Bundle shown) {
        if (row == null) return false;
        String mac = shown.getString("mac", "");
        String deviceId = shown.getString("deviceId", "");
        // Try WearableDevice.getData()
        try {
            if (Boolean.TRUE.equals(XposedHelpers.callMethod(row, "isWearableDevice"))) {
                Object data = XposedHelpers.callMethod(row, "getData");
                if (data != null) {
                    String rowMac = String.valueOf(XposedHelpers.callMethod(data, "getMac"));
                    if (mac.equalsIgnoreCase(rowMac)) return true;
                    String rowId = String.valueOf(XposedHelpers.callMethod(data, "getDeviceUniqueId"));
                    if (!deviceId.isEmpty() && deviceId.equals(rowId)) return true;
                }
            }
        } catch (Throwable older) { }
        // Try field "a" (6.11.7 renamed)
        try {
            Object data = XposedHelpers.getObjectField(row, "a");
            if (data != null) {
                String rowMac = String.valueOf(XposedHelpers.callMethod(data, "getMac"));
                if (mac.equalsIgnoreCase(rowMac)) return true;
            }
        } catch (Throwable renamed) { }
        return false;
    }

    /** Poll the bridge provider for band state. */
    private static void observeSnapshots(Context context, ClassLoader loader) {
        final Context app = context.getApplicationContext();
        Runnable[] refresh = new Runnable[1];
        refresh[0] = () -> {
            Bundle result = fromProvider(app);
            if (result != null) {
                snapshot = result;
            }
            main.post(() -> {
                Bundle previous = snapshot;
                if (result != null) {
                    snapshot = result;
                }
            });
            worker.postDelayed(refresh[0], 5_000L);
        };
        ContentObserver observer = new ContentObserver(worker) {
            @Override
            public void onChange(boolean selfChange) {
                worker.removeCallbacks(refresh[0]);
                worker.post(refresh[0]);
            }
        };
        worker.post(() -> {
            try {
                HookRuntime.observe(app.getContentResolver(), DeviceCardProvider.URI, true, observer);
            } catch (Throwable failure) {
                HookRuntime.log("MYDEVICES_OBSERVER_UNAVAILABLE " + failure.getClass().getSimpleName());
            }
            refresh[0].run();
        });
    }

    private static Bundle fromProvider(Context context) {
        try {
            Bundle result = context.getContentResolver().call(
                DeviceCardProvider.URI, "bandDisplay", null, null);
            if (result == null) return null;
            if (!(result.get("registered") instanceof Boolean)) return null;
            if (result.getBoolean("registered")
                    && (result.getString("deviceId", "").isBlank()
                        || result.getString("mac", "").isBlank()
                        || result.getString("name", "").isBlank())) return null;
            return new Bundle(result);
        } catch (Throwable failure) {
            return null;
        }
    }
}
