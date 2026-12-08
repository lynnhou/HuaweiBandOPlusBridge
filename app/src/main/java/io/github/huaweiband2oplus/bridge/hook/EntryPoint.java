package io.github.huaweiband2oplus.bridge.hook;

import android.content.Context;
import android.util.Log;
import androidx.annotation.NonNull;
import io.github.libxposed.api.XposedModule;

import io.github.huaweiband2oplus.bridge.service.EnvironmentTargets;

import java.lang.reflect.Method;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * libxposed API 102 entry point.
 * Hooks into OPPO Health (com.heytap.health) and device center (com.heytap.mydevices).
 */
public final class EntryPoint extends XposedModule {
    private static final String HEALTH_PACKAGE = "com.heytap.health";
    private static final String DEVICES_PACKAGE = "com.heytap.mydevices";
    private static final AtomicBoolean healthInstalled = new AtomicBoolean();
    private static final AtomicBoolean devicesInstalled = new AtomicBoolean();

    private final CopyOnWriteArrayList<String> targetPackages = new CopyOnWriteArrayList<>();

    @Override
    public void onModuleLoaded(@NonNull ModuleLoadedParam param) {
        log(Log.INFO, "HuaweiBandOPlus", "MODULE_LOADED process=" + param.getProcessName());
    }

    @Override
    public void onPackageReady(@NonNull PackageReadyParam param) {
        String pkg = param.getPackageName();
        if (!EnvironmentTargets.isKnown(pkg)) return;
        targetPackages.add(pkg);
        log(Log.INFO, "HuaweiBandOPlus", "PACKAGE_READY pkg=" + pkg);
        dispatch(pkg, param.getClassLoader());
    }

    private void dispatch(String pkg, ClassLoader loader) {
        if (HEALTH_PACKAGE.equals(pkg)) {
            installHealthHooks(pkg, loader);
        } else if (DEVICES_PACKAGE.equals(pkg)) {
            installDeviceHooks(pkg, loader);
        }
    }

    private void installHealthHooks(String pkg, ClassLoader loader) {
        if (!healthInstalled.compareAndSet(false, true)) return;
        log(Log.INFO, "HuaweiBandOPlus", "INSTALLING_HEALTH_HOOKS pkg=" + pkg);

        try {
            Class<?> appClass = Class.forName("com.heytap.health.SportHealthApplication", false, loader);
            Method onCreate = appClass.getMethod("onCreate");
            hook(onCreate).intercept(chain -> {
                // Let the original onCreate run first
                chain.proceed();
                Context context = (Context) chain.getThisObject();
                try {
                    OHealthHealthImportHook.install(context, loader);
                    log(Log.INFO, "HuaweiBandOPlus", "HEALTH_IMPORT_HOOK_INSTALLED");
                } catch (Throwable t) {
                    log(Log.ERROR, "HuaweiBandOPlus", "HEALTH_IMPORT_HOOK_FAILED " + t.getClass().getSimpleName());
                }
                return null;
            });
            log(Log.INFO, "HuaweiBandOPlus", "HEALTH_APP_HOOKED");
        } catch (Throwable t) {
            log(Log.ERROR, "HuaweiBandOPlus", "HEALTH_APP_CLASS_NOT_FOUND " + t.getClass().getSimpleName());
        }
    }

    private void installDeviceHooks(String pkg, ClassLoader loader) {
        if (!devicesInstalled.compareAndSet(false, true)) return;
        log(Log.INFO, "HuaweiBandOPlus", "INSTALLING_DEVICE_HOOKS pkg=" + pkg);
        try {
            OHealthDeviceHook.install(pkg, loader);
            log(Log.INFO, "HuaweiBandOPlus", "DEVICE_HOOK_INSTALLED");
        } catch (Throwable t) {
            log(Log.ERROR, "HuaweiBandOPlus", "DEVICE_HOOK_FAILED " + t.getClass().getSimpleName());
        }
    }
}
