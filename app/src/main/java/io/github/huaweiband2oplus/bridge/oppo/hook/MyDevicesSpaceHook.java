// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.hook;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.HookRuntime;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XC_MethodHook;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XposedBridge;
import io.github.huaweiband2oplus.bridge.oppo.integration.DeviceCardProvider;
import io.github.huaweiband2oplus.bridge.oppo.data.BandCatalog;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.MessageDigest;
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
 *   <li>DeviceAppConfigManager — inject virtual DeviceApp into cache list; isSupport()=true;
 *       getDeviceApp(pkg)=virtual app. Without these a list re-scan drops the virtual device.</li>
 *   <li>ConfigurationManager — inject virtual DeviceAppConfig into the config map AND every
 *       query result (getAppConfigurations / getOrParseCardXmlConfig / queryAppConfig).
 *       The 1.3.1 version created the virtual config but never captured the manager instance,
 *       so the map injection never ran and an OPPO-Health-triggered re-query dropped the card.</li>
 *   <li>AppAgentManager — capture IDeviceAppObserver to push state updates; block removal.</li>
 *   <li>Provider query class — return DeviceModel JSON when URI matches virtual authority.</li>
 *   <li>DeviceInfoKt / DeviceIconConverter — serve our bundled Huawei band render PNG from
 *       MyDevices' own cache dir via its FileProvider, so the card shows the real band shape
 *       instead of the gray default wristband glyph.</li>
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
    private static final String DEVICE_INFO_KT_CLASS = "com.oplus.mydevices.domain.entities.device.DeviceInfoKt";
    private static final String DEVICE_ICON_CONVERTER_CLASS = "com.heytap.mydevices.core.converter.product.DeviceIconConverter";
    private static final String IDEVICE_CLASS = "com.oplus.mydevices.domain.ports.device.IDevice";
    private static final String DEFAULT_BAND_ICON = "android.resource://" + HOST + "/drawable/default_wristband";
    private static final String DEFAULT_WATCH_ICON = "android.resource://" + HOST + "/drawable/default_watch";
    /** Exact FileProvider URI in MyDevices 17.25.15 res/xml/file_paths.xml:
     *  <cache-path name="deviceIcon" path="device_image/" />. */
    private static final String FILE_PROVIDER_URI_PREFIX = "content://com.oplus.mydevices.fileprovider/deviceIcon/";
    private static final String ICON_FILE_PREFIX = "o2o_band_icon_";
    private static final String ICON_CACHE_PREFS = SELF_PKG + ".mydevices_icon_cache_v1";
    private static final String CACHE_SUBDIR = "device_image";

    private static volatile Bundle snapshot;
    private static volatile Context appContext;
    private static Handler worker;

    private MyDevicesSpaceHook() {}

    public static void install(Context context, ClassLoader loader) {
        if (context == null || loader == null) return;
        String processName = android.app.Application.getProcessName();
        if (!HOST.equals(processName)) return;
        appContext = context.getApplicationContext();
        HandlerThread thread = HookRuntime.thread("O2O-MyDevicesHook");
        worker = new Handler(thread.getLooper());

        // Install hooks synchronously before the app's onCreate runs
        boolean supportOk = installSupportHooks(loader);
        boolean configOk = installConfigHooks(loader);
        boolean observerOk = installObserverHooks(loader);
        Class<?> queryCls = resolveProviderQueryByReflection(loader);
        boolean queryOk = queryCls != null && installProviderQueryHooks(queryCls, loader);
        boolean iconOk = installIconHooks(loader);

        HookRuntime.log("MYDEVICES_HOOKS support=" + supportOk
                + " config=" + configOk + " observer=" + observerOk
                + " query=" + queryOk + " icon=" + iconOk);

        // Restore the icon cached by a previous MyDevices run so the card has the right
        // picture immediately after the process restarts.
        restoreCachedIcon();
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

    private static boolean registered(Bundle snap) {
        return snap != null && snap.getBoolean("registered", false);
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

            // WatchLink also hooks isSupport(pkg) and getDeviceApp(pkg): when MyDevices
            // re-scans the app list (e.g. after OPPO Health starts), these are the queries
            // that decide whether our virtual app still exists. Without them the scan
            // concludes the package is unsupported and the card disappears.
            try {
                Method isSupport = mgrCls.getDeclaredMethod("isSupport", String.class);
                XposedBridge.hookMethod(isSupport, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (registered(snapshot) && SELF_PKG.equals(param.args[0])) {
                            param.setResult(Boolean.TRUE);
                        }
                    }
                });
                HookRuntime.log("MYDEVICES_SUPPORT_IS_SUPPORT_HOOK_INSTALLED");
            } catch (NoSuchMethodException ignored) { }

            try {
                Method getDeviceApp = mgrCls.getDeclaredMethod("getDeviceApp", String.class);
                XposedBridge.hookMethod(getDeviceApp, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (registered(snapshot) && SELF_PKG.equals(param.args[0])
                                && virtualDeviceApp != null) {
                            param.setResult(virtualDeviceApp);
                        }
                    }
                });
                HookRuntime.log("MYDEVICES_SUPPORT_GET_DEVICE_APP_HOOK_INSTALLED");
            } catch (NoSuchMethodException ignored) { }

            // Hook getAppConfigurations to inject virtual DeviceApp
            try {
                Method getConfigs = mgrCls.getDeclaredMethod("getAppConfigurations");
                XposedBridge.hookMethod(getConfigs, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!registered(snapshot) || virtualDeviceApp == null) return;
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
                                if (!registered(snapshot) || virtualDeviceApp == null) return;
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
                    SELF_PKG, 1L, "1.3.2", cardCfg, -1, VIRTUAL_AUTHORITY, VIRTUAL_TABLE);

            // Find config map field
            for (Field f : cfgMgrCls.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && Map.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    configManagerMapField = f;
                    break;
                }
            }

            // ① getAppConfigurations(): inject our config into the result AND capture the
            // manager instance. The capture is what 1.3.1 never did, so putInConfigMap()
            // always got a null manager and the map injection was dead code.
            try {
                Method getPkg = appCfgCls.getMethod("getPackageName");
                Method getConfigs = cfgMgrCls.getDeclaredMethod("getAppConfigurations");
                XposedBridge.hookMethod(getConfigs, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        capturedConfigManager = param.thisObject;
                        if (!registered(snapshot) || virtualDeviceAppConfig == null) return;
                        Object result = param.getResult();
                        if (!(result instanceof List<?> list)) return;
                        for (Object item : list) {
                            if (item != null && SELF_PKG.equals(safeInvoke(getPkg, item))) return;
                        }
                        List<Object> copy = new ArrayList<>(list);
                        copy.add(virtualDeviceAppConfig);
                        param.setResult(copy);
                    }
                });
                HookRuntime.log("MYDEVICES_CONFIG_CONFIGS_HOOK_INSTALLED");
            } catch (NoSuchMethodException ignored) { }

            // ② getOrParseCardXmlConfig(pkg): card XML re-parse path (refresh) —
            // return our virtual config instead of parsing a nonexistent XML.
            try {
                Method getOrParse = cfgMgrCls.getDeclaredMethod("getOrParseCardXmlConfig", String.class);
                XposedBridge.hookMethod(getOrParse, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        capturedConfigManager = param.thisObject;
                        if (registered(snapshot) && SELF_PKG.equals(param.args[0])
                                && virtualDeviceAppConfig != null) {
                            param.setResult(virtualDeviceAppConfig);
                        }
                    }
                });
                HookRuntime.log("MYDEVICES_CONFIG_XML_HOOK_INSTALLED");
            } catch (NoSuchMethodException ignored) { }

            // ③ queryAppConfig(): full config re-query (what an OPPO Health start
            // triggers). Re-put our entry before and after so the rebuilt map keeps it.
            try {
                Method queryAppConfig = cfgMgrCls.getDeclaredMethod("queryAppConfig");
                XposedBridge.hookMethod(queryAppConfig, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        capturedConfigManager = param.thisObject;
                        if (registered(snapshot)) putInConfigMap(param.thisObject, true);
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (registered(snapshot)) putInConfigMap(param.thisObject, true);
                    }
                });
                HookRuntime.log("MYDEVICES_CONFIG_QUERY_HOOK_INSTALLED");
            } catch (NoSuchMethodException ignored) { }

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
                        hookConcreteObserverRemoval(param.args[1].getClass());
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
                            if (param.args.length > 0 && isOurKey(param.args[0])) {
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
            // to catch removal through alternative paths. A removal keyed by OUR DEVICE ID
            // (not the package name) must be blocked too — that is the path OPPO Health's
            // startup triggers.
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
                                if (param.args.length > 0 && isOurKey(param.args[0])) {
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

    /** True when the argument is our package name or our virtual device id. */
    private static boolean isOurKey(Object arg) {
        if (!(arg instanceof String key)) return false;
        if (SELF_PKG.equals(key)) return true;
        return !key.isEmpty() && key.equals(currentDeviceId());
    }

    private static final java.util.Set<Class<?>> observerRemovalHooked =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /**
     * Hook the CONCRETE observer class's onDeviceRemoved: when OPPO Health opens and
     * something removes our virtual device by id, block the notification here and
     reset the added flag, so the next periodic poll re-adds the card via onDeviceAdd
     * (the 1.3.2-first-try only sent onDeviceUpdated after a removal, which cannot
     * resurrect a dropped card).
     */
    private static void hookConcreteObserverRemoval(Class<?> implClass) {
        if (implClass == null || !observerRemovalHooked.add(implClass)) return;
        try {
            Method onRemoved = implClass.getMethod("onDeviceRemoved",
                    String.class, boolean.class, String.class);
            XposedBridge.hookMethod(onRemoved, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length > 0 && isOurKey(param.args[0])) {
                        param.setResult(null);
                        observerAddedDevice = false;      // next poll re-adds via onDeviceAdd
                        HookRuntime.log("MYDEVICES_DEVICE_REMOVE_BLOCKED");
                        Object mgr = capturedConfigManager;
                        if (mgr != null) putInConfigMap(mgr, true);
                    }
                }
            });
            HookRuntime.log("MYDEVICES_OBSERVER_REMOVAL_GUARD " + implClass.getSimpleName());
        } catch (Throwable missing) {
            HookRuntime.log("MYDEVICES_OBSERVER_REMOVAL_GUARD_UNAVAILABLE " + missing.getClass().getSimpleName());
        }
    }

    /** Re-inject the device after it was removed. */
    private static void reinjectDevice() {
        Bundle snap = snapshot;
        if (!registered(snap)) return;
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
        if (obs == null || !registered(snap)) return;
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
                        if (!registered(snapshot)) {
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
                        if (!registered(snapshot)) {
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

    // ── Icon hooks: serve our bundled Huawei render through MyDevices' own converter ──

    private static volatile File customIconFile;
    private static volatile String customIconDeviceId = "";
    private static volatile String customIconModel = "";
    private static volatile long lastIconRequestMs;

    private static boolean installIconHooks(ClassLoader loader) {
        int installed = 0;
        // Plugin lookup: MyDevices asks the plugin package for the device icon; for the
        // virtual device answer with MyDevices itself (WatchLink-verified behaviour).
        try {
            Class<?> ktCls = Class.forName(DEVICE_INFO_KT_CLASS, false, loader);
            Class<?> iDeviceCls = Class.forName(IDEVICE_CLASS, false, loader);
            Method getPkg = iDeviceCls.getMethod("getPackageName");
            Method getId = iDeviceCls.getMethod("getId");
            Method lookup = ktCls.getDeclaredMethod("getPluginLookupPackage", iDeviceCls);
            XposedBridge.hookMethod(lookup, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (registered(snapshot) && isVirtualDevice(param.args[0], getPkg, getId)) {
                        param.setResult(HOST);
                    }
                }
            });
            installed++;
        } catch (Throwable ignored) { }

        try {
            Class<?> converterCls = Class.forName(DEVICE_ICON_CONVERTER_CLASS, false, loader);
            Class<?> iDeviceCls = Class.forName(IDEVICE_CLASS, false, loader);
            Method getId = iDeviceCls.getMethod("getId");

            try {
                Method getIconFile = converterCls.getDeclaredMethod("getIconFileByRawUri", iDeviceCls);
                XposedBridge.hookMethod(getIconFile, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        File icon = currentCustomIconFile();
                        if (icon != null && isOurIconDevice(param.args[0], getId)) {
                            param.setResult(icon);
                        }
                    }
                });
                installed++;
            } catch (NoSuchMethodException ignored) { }

            try {
                Method convertUri = converterCls.getDeclaredMethod("convertIconUri", iDeviceCls);
                XposedBridge.hookMethod(convertUri, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        File icon = currentCustomIconFile();
                        if (icon != null && isOurIconDevice(param.args[0], getId)) {
                            param.setResult(FILE_PROVIDER_URI_PREFIX + icon.getName());
                        }
                    }
                });
                installed++;
            } catch (NoSuchMethodException ignored) { }

            try {
                Method getBitmap = converterCls.getDeclaredMethod("getDeviceBitmapIcon", iDeviceCls, int.class);
                XposedBridge.hookMethod(getBitmap, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        File icon = currentCustomIconFile();
                        if (icon != null && isOurIconDevice(param.args[0], getId)) {
                            try {
                                Bitmap bmp = BitmapFactory.decodeFile(icon.getAbsolutePath());
                                if (bmp != null) param.setResult(bmp);
                            } catch (Throwable ignored) { }
                        }
                    }
                });
                installed++;
            } catch (NoSuchMethodException ignored) { }
        } catch (Throwable ignored) { }

        HookRuntime.log("MYDEVICES_ICON_HOOKS_INSTALLED count=" + installed);
        return installed > 0;
    }

    private static boolean isOurIconDevice(Object dev, Method getId) {
        if (dev == null) return false;
        Object id = safeInvoke(getId, dev);
        return id instanceof String s && customIconDeviceId.equals(s);
    }

    private static boolean isVirtualDevice(Object dev, Method getPkg, Method getId) {
        if (dev == null) return false;
        if (SELF_PKG.equals(safeInvoke(getPkg, dev))) return true;
        Object id = safeInvoke(getId, dev);
        return id instanceof String s && s.equals(currentDeviceId());
    }

    private static String currentDeviceId() {
        Bundle snap = snapshot;
        return snap == null ? "" : snap.getString("deviceId", "");
    }

    /** The cached icon file if it belongs to the CURRENT device; null otherwise. */
    private static File currentCustomIconFile() {
        File f = customIconFile;
        return currentDeviceId().equals(customIconDeviceId)
                && f != null && f.isFile() && f.length() > 64 ? f : null;
    }

    private static File iconCacheDir() {
        Context ctx = appContext;
        if (ctx == null) return null;
        File base = ctx.getCacheDir();
        if (base == null) return null;
        File dir = new File(base, CACHE_SUBDIR);
        if (!dir.isDirectory() && !dir.mkdirs()) return null;
        return dir;
    }

    /** Short hex digest used both as change detector and as the cached file name suffix. */
    private static String iconHash(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(8);
            for (int i = 0; i < 4; i++) hex.append(String.format("%02x", digest[i] & 0xff));
            return hex.toString();
        } catch (Throwable t) {
            return Integer.toHexString(bytes.length);
        }
    }

    /** Write the provider-supplied band render into MyDevices' own cache dir so its
     *  FileProvider (deviceIcon/) and icon converter can serve it. */
    private static void persistIcon(String deviceId, String model, byte[] pngBytes) {
        if (deviceId == null || deviceId.isEmpty() || pngBytes == null
                || pngBytes.length <= 64 || pngBytes.length > 220 * 1024) return;
        File dir = iconCacheDir();
        if (dir == null) return;
        String hash = iconHash(pngBytes);
        String fileName = ICON_FILE_PREFIX + hash + ".png";
        File target = new File(dir, fileName);
        if (target.isFile() && target.length() == pngBytes.length) {
            customIconFile = target;
            customIconDeviceId = deviceId;
            customIconModel = model;
            return;
        }
        File tmp = new File(dir, ICON_FILE_PREFIX + hash + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(pngBytes);
            out.flush();
        } catch (Exception failure) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(target)) {
            tmp.delete();
            return;
        }
        // Drop icons from older hashes so the cache stays one file.
        File[] existing = dir.listFiles();
        if (existing != null) {
            for (File old : existing) {
                if (old.isFile() && old.getName().startsWith(ICON_FILE_PREFIX)
                        && !old.getName().equals(target.getName())) {
                    old.delete();
                }
            }
        }
        customIconFile = target;
        customIconDeviceId = deviceId;
        customIconModel = model;
        HookRuntime.log("MYDEVICES_ICON_SAVED " + target.getName() + " model=" + model);
        try {
            appContext.getSharedPreferences(ICON_CACHE_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString("deviceId", deviceId)
                    .putString("model", model == null ? "" : model)
                    .putString("fileName", target.getName())
                    .apply();
        } catch (Throwable ignored) { }
    }

    private static void restoreCachedIcon() {
        Context ctx = appContext;
        if (ctx == null) return;
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(ICON_CACHE_PREFS, Context.MODE_PRIVATE);
            String deviceId = prefs.getString("deviceId", "");
            String fileName = prefs.getString("fileName", "");
            if (deviceId.isEmpty() || fileName.isEmpty()) return;
            File dir = iconCacheDir();
            if (dir == null) return;
            File f = new File(dir, fileName);
            if (f.isFile() && f.length() > 64) {
                customIconFile = f;
                customIconDeviceId = deviceId;
                customIconModel = prefs.getString("model", "");
                HookRuntime.log("MYDEVICES_ICON_RESTORED " + fileName);
            }
        } catch (Throwable ignored) { }
    }

    /** True when the poll should ask the provider for the render bytes: no icon yet,
     *  a different device, or a changed band model (different bundled render). */
    private static boolean iconWanted(Bundle snap) {
        if (currentCustomIconFile() != null
                && currentDeviceId().equals(customIconDeviceId)) {
            String model = snap == null ? "" : snap.getString("modelId", "");
            if (model.equals(customIconModel)) return false;
        }
        return true;
    }

    // ── DeviceModel JSON generation ──

    private static String currentDeviceJson() {
        Bundle snap = snapshot;
        if (!registered(snap)) return "";
        String deviceId = snap.getString("deviceId", "");
        String mac = snap.getString("mac", "");
        String name = snap.getString("name", "华为穿戴设备");
        boolean connected = snap.getBoolean("connected", false);
        int battery = snap.getInt("battery", -1);
        boolean charging = snap.getBoolean("charging", false);
        String model = snap.getString("modelId", "OB19B1");
        String deviceType = BandCatalog.spaceType(model);
        boolean isWatch = BandCatalog.watchForm(model);
        File icon = currentCustomIconFile();
        // The FileProvider URI only resolves inside the MyDevices process, which is
        // exactly where this JSON is consumed.
        String iconUri = icon != null ? FILE_PROVIDER_URI_PREFIX + icon.getName()
                : (isWatch ? DEFAULT_WATCH_ICON : DEFAULT_BAND_ICON);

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
        appendField(sb, "associatedPackageName", SELF_PKG, true);
        sb.append(",\"isActive\":true");
        sb.append(",\"cardStyle\":1");
        sb.append(",\"timestamp\":").append(ts);
        sb.append(",\"versionCode\":1");
        sb.append(",\"feature\":0");
        sb.append(",\"linkageVersion\":1");
        sb.append(",\"autoSwitch\":false");
        sb.append(",\"revision\":").append(ts);
        sb.append(",\"connection\":{");
        appendField(sb, "connectState", connectState, false);
        appendField(sb, "coordinationState", "DEFAULT", true);
        sb.append(",\"lastConnectTime\":").append(connected ? ts : 0L);
        sb.append(",\"lastDisconnectTime\":").append(connected ? 0L : ts);
        sb.append('}');
        // Battery arrays are always present (empty when unknown), matching the
        // WatchLink-verified format MyDevices 17.25.15 parses.
        StringBuilder batInfo = new StringBuilder("[");
        StringBuilder batInts = new StringBuilder("[");
        if (battery >= 0 && battery <= 100) {
            batInfo.append("{\"batteryType\":\"SINGLE\",\"value\":").append(battery)
                    .append(",\"charge\":").append(charging).append('}');
            batInts.append(battery);
        }
        batInfo.append(']');
        batInts.append(']');
        sb.append(",\"mBatteryInfoList\":").append(batInfo);
        sb.append(",\"mBatteryList\":").append(batInts);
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
                byte[] iconPng = result.getByteArray("iconPng");
                if (iconPng != null && iconPng.length > 64) {
                    persistIcon(result.getString("deviceId", ""),
                            result.getString("modelId", ""), iconPng);
                }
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
        Bundle extras = null;
        // Ask for the bundled render only while we don't have one for this device+model.
        // Throttled to one request per 30 s so the steady-state poll stays a tiny bundle.
        if (snapshot != null && iconWanted(snapshot)
                && SystemClock.elapsedRealtime() - lastIconRequestMs > 30_000L) {
            lastIconRequestMs = SystemClock.elapsedRealtime();
            extras = new Bundle();
            extras.putBoolean("needIcon", true);
        }
        try {
            Bundle result = context.getContentResolver().call(
                DeviceCardProvider.URI, "bandDisplay", null, extras);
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
                        byte[] iconPng = result.getByteArray("iconPng");
                        if (iconPng != null && iconPng.length > 64) {
                            persistIcon(result.getString("deviceId", ""),
                                    result.getString("modelId", ""), iconPng);
                        }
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
