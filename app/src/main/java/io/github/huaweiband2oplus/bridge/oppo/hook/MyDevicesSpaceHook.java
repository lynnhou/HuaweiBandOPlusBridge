// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.hook;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Bundle;
import android.os.SystemClock;

import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.HookRuntime;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XC_MethodHook;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XposedBridge;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XposedHelpers;
import io.github.huaweiband2oplus.bridge.oppo.HostIdentity;
import io.github.huaweiband2oplus.bridge.oppo.integration.DeviceCardProvider;
import io.github.huaweiband2oplus.bridge.oppo.data.BandCatalog;
import io.github.huaweiband2oplus.bridge.oppo.data.DeviceImageStore;
import io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Hooks the ColorOS device-space process (com.heytap.mydevices) and injects our Huawei band
 * card directly into the device list, following the approach used by the WatchLink project.
 *
 * <p>WatchLink does NOT use a ContentProvider for device space. Instead, it hooks directly
 * into the MyDevices process's internal classes: DeviceAppConfigManager, ConfigurationManager,
 * AppAgentManager, and the provider query class. This hook mirrors that approach.</p>
 *
 * <p>Key classes hooked (class names from WatchLink reverse engineering of MyDevices 17.25.15):</p>
 * <ul>
 *   <li>DeviceAppConfigManager — inject virtual DeviceApp into cache list</li>
 *   <li>ConfigurationManager — inject virtual DeviceAppConfig into config map</li>
 *   <li>AppAgentManager — capture IDeviceAppObserver to push state updates</li>
 *   <li>Provider query class — return DeviceModel JSON when URI matches virtual authority</li>
 * </ul>
 */
public final class MyDevicesSpaceHook {
    private static final String HOST = "com.heytap.mydevices";
    private static final String SELF_PKG = "io.github.huaweiband2oplus.bridge";

    // Virtual authority/URI — not a real ContentProvider, just a URI marker
    private static final String VIRTUAL_AUTHORITY = "o2o.virtual.devices";
    private static final String VIRTUAL_TABLE = "device_info_table_new";

    // Known class names from WatchLink reverse engineering
    private static final String DEVICE_APP_CONFIG_MGR = "com.heytap.mydevices.core.config.DeviceAppConfigManager";
    private static final String CONFIGURATION_MGR = "com.heytap.mydevices.core.config.ConfigurationManager";
    private static final String APP_AGENT_MGR = "com.heytap.mydevices.core.agent.AppAgentManager";
    private static final String DEVICE_APP_SCANNER = "com.heytap.mydevices.core.device.DeviceAppScannerImpl";
    private static final String DEVICE_APP_CLASS = "com.oplus.mydevices.domain.entities.config.DeviceApp";
    private static final String DEVICE_APP_CONFIG_CLASS = "com.oplus.mydevices.domain.entities.config.DeviceAppConfig";
    private static final String CARD_CONFIG_CLASS = "com.oplus.mydevices.domain.entities.config.CardConfig";
    private static final String DEVICE_APP_OBSERVER_CLASS = "com.oplus.mydevices.domain.ports.scanner.IDeviceAppObserver";
    private static final String DEL_DEVICE_METHOD_CLASS = "com.oplus.mydevices.domain.entities.config.DelDeviceMethod";
    private static final String DEFAULT_BAND_ICON = "android.resource://" + HOST + "/drawable/default_wristband";
    private static final String DEFAULT_WATCH_ICON = "android.resource://" + HOST + "/drawable/default_watch";
    private static final String FALLBACK_ICON = "android.resource://" + HOST + "/drawable/default_device";

    private static volatile Bundle snapshot;
    private static volatile Context appContext;
    private static Handler worker;
    private static Handler main;

    private MyDevicesSpaceHook() {}

    public static void install(Context context, ClassLoader loader) {
        if (context == null || loader == null) return;
        String processName = android.app.Application.getProcessName();
        if (!HOST.equals(processName)) return;
        appContext = context.getApplicationContext();
        main = HookRuntime.main();
        HandlerThread thread = HookRuntime.thread("O2O-MyDevicesHook");
        worker = new Handler(thread.getLooper());

        // Install hooks synchronously before the app's onCreate runs
        boolean supportOk = installSupportHooks(loader);
        boolean configOk = installConfigHooks(loader);
        boolean observerOk = installObserverHooks(loader);
        Class<?> queryCls = resolveProviderQueryByReflection(loader);
        boolean queryOk = queryCls != null && installProviderQueryHooks(queryCls, loader);

        HookRuntime.log("MYDEVICES_HOOKS support=" + supportOk
                + " config=" + configOk + " observer=" + observerOk
                + " query=" + queryOk);

        // Start polling the bridge provider for band state
        observeSnapshots(context);

        // Register broadcast receiver for sync from app process
        registerSyncReceiver(context);

        // Periodic re-inject: every 10 seconds, check if our device is still in the
        // observer list and re-add if it was removed. This handles the case where
        // OPPO Health startup triggers a device list refresh that removes our card.
        worker.postDelayed(new Runnable() {
            @Override public void run() {
                if (snapshot != null && snapshot.getBoolean("registered", false)) {
                    reinjectDevice();
                }
                worker.postDelayed(this, 10_000L);
            }
        }, 10_000L);
    }

    // ── Support hooks: inject virtual DeviceApp into cache list ──

    private static volatile Object virtualDeviceApp;

    private static boolean installSupportHooks(ClassLoader loader) {
        try {
            Class<?> mgrCls = Class.forName(DEVICE_APP_CONFIG_MGR, false, loader);
            Class<?> deviceAppCls = Class.forName(DEVICE_APP_CLASS, false, loader);
            Class<?> delMethodCls = Class.forName(DEL_DEVICE_METHOD_CLASS, false, loader);

            // Create virtual DeviceApp
            Object delNone = null;
            try {
                delNone = Enum.valueOf(delMethodCls.asSubclass(Enum.class), "NONE");
            } catch (Throwable ignored) { }

            Constructor<?> ctor = deviceAppCls.getDeclaredConstructor(
                    String.class, String.class, long.class, int.class,
                    boolean.class, boolean.class, Boolean.class, delMethodCls != null ? delMethodCls : Object.class);
            ctor.setAccessible(true);
            virtualDeviceApp = ctor.newInstance(
                    "O2O Bridge", SELF_PKG, 1L, 0, false, false, Boolean.FALSE, delNone);

            Method getPkg = deviceAppCls.getMethod("getPackageName");

            // Hook getAppConfigurations to inject virtual DeviceApp
            try {
                Method getConfigs = mgrCls.getDeclaredMethod("getAppConfigurations");
                XposedBridge.hookMethod(getConfigs, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (snapshot == null || !snapshot.getBoolean("registered", false)) return;
                        Object result = param.getResult();
                        if (!(result instanceof List<?> list)) return;
                        for (Object item : list) {
                            if (item != null && SELF_PKG.equals(safeInvoke(getPkg, item))) return;
                        }
                        List<Object> copy = new ArrayList<>(list);
                        copy.add(virtualDeviceApp);
                        param.setResult(copy);
                    }
                });
                HookRuntime.log("MYDEVICES_SUPPORT_HOOK_INSTALLED");
                return true;
            } catch (NoSuchMethodException ignored) {
                // Try alternative: find any method returning CopyOnWriteArrayList
                for (Method m : mgrCls.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                    if (m.getParameterCount() != 0) continue;
                    if (CopyOnWriteArrayList.class.isAssignableFrom(m.getReturnType())) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                if (snapshot == null || !snapshot.getBoolean("registered", false)) return;
                                Object result = param.getResult();
                                if (!(result instanceof List<?> list)) return;
                                for (Object item : list) {
                                    if (item != null && SELF_PKG.equals(safeInvoke(getPkg, item))) return;
                                }
                                if (result instanceof CopyOnWriteArrayList) {
                                    CopyOnWriteArrayList<Object> copy = new CopyOnWriteArrayList<>(list);
                                    copy.add(virtualDeviceApp);
                                    param.setResult(copy);
                                } else {
                                    List<Object> copy = new ArrayList<>(list);
                                    copy.add(virtualDeviceApp);
                                    param.setResult(copy);
                                }
                            }
                        });
                        HookRuntime.log("MYDEVICES_SUPPORT_HOOK_INSTALLED alt");
                        return true;
                    }
                }
            }
        } catch (Throwable failure) {
            HookRuntime.log("MYDEVICES_SUPPORT_HOOK_FAILED " + failure.getClass().getSimpleName());
        }
        return false;
    }

    // ── Config hooks: inject virtual DeviceAppConfig ──

    private static volatile Object virtualDeviceAppConfig;
    private static volatile Field configManagerMapField;

    private static boolean installConfigHooks(ClassLoader loader) {
        try {
            Class<?> cfgMgrCls = Class.forName(CONFIGURATION_MGR, false, loader);
            Class<?> appCfgCls = Class.forName(DEVICE_APP_CONFIG_CLASS, false, loader);
            Class<?> cardCfgCls = Class.forName(CARD_CONFIG_CLASS, false, loader);

            // Create CardConfig
            Constructor<?> cardCtor = cardCfgCls.getDeclaredConstructor(
                    String.class, long.class, int.class, int.class);
            cardCtor.setAccessible(true);
            Object cardCfg = cardCtor.newInstance(SELF_PKG, 1L, 0, 1);

            // Create DeviceAppConfig
            Constructor<?> appCfgCtor = appCfgCls.getDeclaredConstructor(
                    String.class, long.class, String.class, cardCfgCls, int.class, String.class, String.class);
            appCfgCtor.setAccessible(true);
            virtualDeviceAppConfig = appCfgCtor.newInstance(
                    SELF_PKG, 1L, "1.3.1", cardCfg, -1, VIRTUAL_AUTHORITY, VIRTUAL_TABLE);

            // Find config map field
            for (Field f : cfgMgrCls.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && Map.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    configManagerMapField = f;
                    break;
                }
            }

            HookRuntime.log("MYDEVICES_CONFIG_HOOK_INSTALLED");
            return true;
        } catch (Throwable failure) {
            HookRuntime.log("MYDEVICES_CONFIG_HOOK_FAILED " + failure.getClass().getSimpleName());
            return false;
        }
    }

    // ── Observer hooks: capture IDeviceAppObserver ──

    private static volatile Object capturedObserver;
    private static volatile Method observerOnAdd;
    private static volatile Method observerOnUpdated;
    private static volatile Method observerOnRemoved;
    private static volatile boolean observerAddedDevice;
    private static volatile String lastObserverDeviceId = "";

    private static boolean installObserverHooks(ClassLoader loader) {
        try {
            Class<?> agentCls = Class.forName(APP_AGENT_MGR, false, loader);
            Class<?> obsCls = Class.forName(DEVICE_APP_OBSERVER_CLASS, false, loader);

            observerOnAdd = obsCls.getMethod("onDeviceAdd", String.class);
            observerOnUpdated = obsCls.getMethod("onDeviceUpdated", String.class);
            try {
                observerOnRemoved = obsCls.getMethod("onDeviceRemoved", String.class, boolean.class, String.class);
            } catch (NoSuchMethodException ignored) { }

            Method addObs = agentCls.getDeclaredMethod("addDeviceObserver", String.class, obsCls);
            XposedBridge.hookMethod(addObs, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (SELF_PKG.equals(param.args[0]) && param.args[1] != null) {
                        capturedObserver = param.args[1];
                        observerAddedDevice = false;
                        HookRuntime.log("MYDEVICES_OBSERVER_CAPTURED");
                        worker.post(MyDevicesSpaceHook::pushObserverState);
                    }
                }
            });

            // Hook removeDeviceObserver to prevent our virtual device from being removed.
            // Try multiple method signatures since the API varies across versions.
            String[] removeNames = {"removeDeviceObserver", "removeObserver", "deregisterObserver"};
            for (String removeName : removeNames) {
                try {
                    Method removeObs = agentCls.getDeclaredMethod(removeName, String.class);
                    XposedBridge.hookMethod(removeObs, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args.length > 0 && SELF_PKG.equals(param.args[0])) {
                                param.setResult(null);
                                HookRuntime.log("MYDEVICES_OBSERVER_REMOVE_BLOCKED");
                                // Re-add the device after a short delay
                                worker.postDelayed(MyDevicesSpaceHook::reinjectDevice, 1000L);
                            }
                        }
                    });
                    HookRuntime.log("MYDEVICES_OBSERVER_REMOVE_HOOK_INSTALLED " + removeName);
                } catch (NoSuchMethodException ignored) { }
            }

            // Also hook any method that takes a String and returns void in the agent manager
            // to catch removal through alternative paths
            try {
                for (Method m : agentCls.getDeclaredMethods()) {
                    if (m.getParameterCount() == 1
                            && m.getParameterTypes()[0] == String.class
                            && m.getReturnType() == void.class
                            && !"addDeviceObserver".equals(m.getName())) {
                        final String methodName = m.getName();
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                if (param.args.length > 0 && SELF_PKG.equals(param.args[0])) {
                                    param.setResult(null);
                                    HookRuntime.log("MYDEVICES_ALT_REMOVE_BLOCKED " + methodName);
                                    worker.postDelayed(MyDevicesSpaceHook::reinjectDevice, 1000L);
                                }
                            }
                        });
                        HookRuntime.log("MYDEVICES_ALT_REMOVE_HOOK_INSTALLED " + methodName);
                    }
                }
            } catch (Throwable ignored) { }
            HookRuntime.log("MYDEVICES_OBSERVER_HOOK_INSTALLED");
            return true;
        } catch (Throwable failure) {
            HookRuntime.log("MYDEVICES_OBSERVER_HOOK_FAILED " + failure.getClass().getSimpleName());
            return false;
        }
    }

    /** Re-inject the device after it was removed. */
    private static void reinjectDevice() {
        Bundle snap = snapshot;
        if (snap == null || !snap.getBoolean("registered", false)) return;
        if (capturedObserver != null) {
            pushObserverState();
        }
        // Also re-inject into config map
        Object mgr = capturedConfigManager;
        if (mgr != null) putInConfigMap(mgr, true);
    }

    private static void pushObserverState() {
        Object obs = capturedObserver;
        Bundle snap = snapshot;
        if (obs == null || snap == null || !snap.getBoolean("registered", false)) return;
        String deviceId = snap.getString("deviceId", "");
        if (deviceId.isEmpty()) return;
        try {
            if (!observerAddedDevice || !deviceId.equals(lastObserverDeviceId)) {
                observerOnAdd.invoke(obs, deviceId);
                observerAddedDevice = true;
                lastObserverDeviceId = deviceId;
            } else if (observerOnUpdated != null) {
                observerOnUpdated.invoke(obs, deviceId);
            }
        } catch (Throwable ignored) { }
    }

    // ── Provider query hooks: return DeviceModel JSON ──

    private static Class<?> resolveProviderQueryByReflection(ClassLoader loader) {
        try {
            Class<?> scannerCls = Class.forName(DEVICE_APP_SCANNER, false, loader);
            for (Method m : scannerCls.getDeclaredMethods()) {
                Class<?> ret = m.getReturnType();
                if (ret == null || ret.isPrimitive() || ret == Object.class
                        || ret.getName().startsWith("java.")) continue;
                try {
                    Method qa = ret.getDeclaredMethod("queryAllDevices", String.class);
                    Method qb = ret.getDeclaredMethod("queryDeviceById", String.class, String.class);
                    if (List.class.isAssignableFrom(qa.getReturnType()) && qb.getReturnType() == String.class) {
                        return ret;
                    }
                } catch (NoSuchMethodException ignored) { }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static boolean installProviderQueryHooks(Class<?> queryCls, ClassLoader loader) {
        try {
            Method queryAll = queryCls.getDeclaredMethod("queryAllDevices", String.class);
            XposedBridge.hookMethod(queryAll, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object rawUri = param.args[0];
                    if (isVirtualUri(rawUri)) {
                        if (snapshot == null || !snapshot.getBoolean("registered", false)) {
                            param.setResult(Collections.emptyList());
                            return;
                        }
                        String json = currentDeviceJson();
                        if (json.isEmpty()) {
                            param.setResult(Collections.emptyList());
                            return;
                        }
                        HookRuntime.log("MYDEVICES_QUERY_SERVED");
                        param.setResult(Collections.singletonList(json));
                    }
                }
            });

            Method queryById = queryCls.getDeclaredMethod("queryDeviceById", String.class, String.class);
            XposedBridge.hookMethod(queryById, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object rawUri = param.args[0];
                    if (isVirtualUri(rawUri)) {
                        if (snapshot == null || !snapshot.getBoolean("registered", false)) {
                            param.setResult("");
                            return;
                        }
                        param.setResult(currentDeviceJson());
                    }
                }
            });
            HookRuntime.log("MYDEVICES_PROVIDER_QUERY_HOOK_INSTALLED");
            return true;
        } catch (Throwable failure) {
            HookRuntime.log("MYDEVICES_PROVIDER_QUERY_HOOK_FAILED " + failure.getClass().getSimpleName());
            return false;
        }
    }

    // ── DeviceModel JSON generation ──

    private static String currentDeviceJson() {
        Bundle snap = snapshot;
        if (snap == null || !snap.getBoolean("registered", false)) return "";
        String deviceId = snap.getString("deviceId", "");
        String mac = snap.getString("mac", "");
        String name = snap.getString("name", "华为穿戴设备");
        boolean connected = snap.getBoolean("connected", false);
        int battery = snap.getInt("battery", -1);
        boolean charging = snap.getBoolean("charging", false);
        // Use the device space's own drawable resources — always accessible to the
        // device space process. Our package's resource URIs are not loadable there.
        String model = snap.getString("modelId", "OB19B1");
        String deviceType = BandCatalog.spaceType(model);
        boolean isWatch = BandCatalog.watchForm(model);
        String iconUri = isWatch ? DEFAULT_WATCH_ICON : DEFAULT_BAND_ICON;

        long ts = System.currentTimeMillis();
        String connectState = connected ? "CONNECTED" : "DISCONNECTED";

        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        appendField(sb, "mDeviceId", deviceId, false);
        appendField(sb, "mDeviceName", name, true);
        appendField(sb, "mMacAddress", mac, true);
        appendField(sb, "modelId", model, true);
        appendField(sb, "mDeviceType", deviceType, true);
        appendField(sb, "iconUrl", iconUri, true);
        appendField(sb, "mIconUrl", iconUri, true);
        appendField(sb, "mConnectState", connectState, true);
        appendField(sb, "mAuthority", VIRTUAL_AUTHORITY, true);
        sb.append(",\"isActive\":").append(connected);
        sb.append(",\"cardStyle\":1");
        sb.append(",\"timestamp\":").append(ts);
        sb.append(",\"versionCode\":1");
        sb.append(",\"feature\":0");
        sb.append(",\"linkageVersion\":0");
        sb.append(",\"autoSwitch\":false");
        sb.append(",\"revision\":").append(ts);
        sb.append(",\"connection\":{");
        appendField(sb, "connectState", connectState, false);
        appendField(sb, "coordinationState", "DEFAULT", true);
        sb.append(",\"lastConnectTime\":").append(connected ? ts : 0L);
        sb.append(",\"lastDisconnectTime\":").append(connected ? 0L : ts);
        sb.append('}');
        if (battery >= 0 && battery <= 100) {
            sb.append(",\"mBatteryInfoList\":[{");
            sb.append("\"batteryType\":\"SINGLE\",\"value\":").append(battery);
            sb.append(",\"charge\":").append(charging);
            sb.append("}],\"mBatteryList\":[").append(battery).append(']');
        }
        sb.append('}');
        return sb.toString();
    }

    private static void appendField(StringBuilder sb, String key, String value, boolean comma) {
        if (comma) sb.append(',');
        sb.append('"').append(key).append("\":\"");
        if (value != null) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                switch (c) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20) {
                            sb.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                }
            }
        }
        sb.append('"');
    }

    // ── Snapshot polling ──

    private static void observeSnapshots(Context context) {
        final Context app = context.getApplicationContext();
        Runnable[] refresh = new Runnable[1];
        refresh[0] = () -> {
            Bundle result = fromProvider(app);
            if (result != null) {
                snapshot = result;
                // Push state to observer if captured
                if (capturedObserver != null) {
                    worker.post(MyDevicesSpaceHook::pushObserverState);
                }
            }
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

    // ── Broadcast IPC from app process to MyDevices ──

    private static final String ACTION_SYNC = SELF_PKG + ".mydevices.SYNC_V1";

    private static void registerSyncReceiver(Context context) {
        final Context app = context.getApplicationContext();
        try {
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (snapshot == null) return;
                    Bundle result = fromProvider(app);
                    if (result != null) {
                        snapshot = result;
                        if (capturedObserver != null) {
                            worker.post(MyDevicesSpaceHook::pushObserverState);
                        }
                        // Also inject into config map
                        Object mgr = capturedConfigManager;
                        if (mgr != null) putInConfigMap(mgr, true);
                    }
                }
            };
            app.registerReceiver(r, new IntentFilter(ACTION_SYNC),
                    Context.RECEIVER_EXPORTED);
            HookRuntime.log("MYDEVICES_SYNC_RECEIVER_REGISTERED");
        } catch (Throwable failure) {
            HookRuntime.log("MYDEVICES_SYNC_RECEIVER_FAILED " + failure.getClass().getSimpleName());
        }
    }

    private static volatile Object capturedConfigManager;

    private static void putInConfigMap(Object mgr, boolean enabled) {
        Field f = configManagerMapField;
        if (mgr == null || f == null || virtualDeviceAppConfig == null) return;
        try {
            Object raw = f.get(mgr);
            if (raw instanceof Map<?, ?> map) {
                @SuppressWarnings("unchecked")
                Map<Object, Object> m = (Map<Object, Object>) map;
                if (enabled) m.put(SELF_PKG, virtualDeviceAppConfig);
                else m.remove(SELF_PKG);
            }
        } catch (Throwable ignored) { }
    }

    // ── Helpers ──

    private static boolean isVirtualUri(Object rawUri) {
        if (!(rawUri instanceof String uri)) return false;
        return uri.contains(VIRTUAL_AUTHORITY);
    }

    private static Object safeInvoke(Method m, Object target) {
        try { return m.invoke(target); } catch (Throwable ignored) { return null; }
    }
}
