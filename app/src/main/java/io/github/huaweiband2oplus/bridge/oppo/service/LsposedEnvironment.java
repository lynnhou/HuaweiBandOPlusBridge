// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.service;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import io.github.huaweiband2oplus.bridge.oppo.data.ModuleReceiptStore;

/**
 * Reports what the app can actually verify about module activation.
 *
 * <p>The runtime receipt is primary: a host process only writes one after the module entry really
 * ran there. The LSPosed manager provider and reflected Xposed classes are auxiliary hints. Neither
 * is treated as proof that this module is enabled, and failures simply fall back to unknown.</p>
 */
public final class LsposedEnvironment {
    public static final String MANAGER_PACKAGE = "org.lsposed.manager";
    private static final String LSPD_PACKAGE = "org.lsposed.lspd";
    private static final String MANAGER_PROVIDER = "content://org.lsposed.manager.provider";

    public enum FrameworkState {
        /** An Xposed-compatible runtime is visible. This does not prove this module is enabled. */
        CONNECTED,
        DISCONNECTED,
        UNSUPPORTED,
        UNKNOWN
    }
    public enum InstallState { INSTALLED, NOT_INSTALLED, UNKNOWN }
    public enum ModuleState {
        UNKNOWN,
        MANAGER_DISABLED,
        NO_XPOSED_ENV,
        MANAGER_ENABLED_BUT_NOT_LOADED,
        ACTIVE
    }

    public static final class ProcessStatus {
        public final String processName;
        public final String state;
        public final String error;
        public final String moduleVersion;
        public final long reportedAt;

        ProcessStatus(String processName, String state, String error,
                      String moduleVersion, long reportedAt) {
            this.processName = processName == null ? "" : processName;
            this.state = state == null ? "" : state;
            this.error = error == null ? "" : error;
            this.moduleVersion = moduleVersion == null ? "" : moduleVersion;
            this.reportedAt = reportedAt;
        }
    }

    public static final class TargetStatus {
        public final String packageName;
        public final String label;
        public final boolean installed;
        public final boolean required;
        public final List<ProcessStatus> processes;

        TargetStatus(String packageName, String label, boolean installed, boolean required,
                     List<ProcessStatus> processes) {
            this.packageName = packageName;
            this.label = label;
            this.installed = installed;
            this.required = required;
            this.processes = List.copyOf(processes);
        }

        public String summaryState() {
            return LsposedEnvironment.summaryState(installed, processes);
        }

        public String title() {
            return processStateTitle(summaryState());
        }
    }

    public static final class Status {
        public final boolean managerInstalled;
        public final InstallState moduleInstallState;
        public final FrameworkState frameworkState;
        public final List<TargetStatus> targets;
        public final String moduleVersion;
        public final ModuleState moduleState;
        public final boolean initFailed;

        Status(boolean managerInstalled, InstallState moduleInstallState,
               FrameworkState frameworkState, List<TargetStatus> targets, String moduleVersion,
               ModuleState moduleState, boolean initFailed) {
            this.managerInstalled = managerInstalled;
            this.moduleInstallState = moduleInstallState;
            this.frameworkState = frameworkState;
            this.targets = List.copyOf(targets);
            this.moduleVersion = moduleVersion == null ? "" : moduleVersion;
            this.moduleState = moduleState == null ? ModuleState.UNKNOWN : moduleState;
            this.initFailed = initFailed;
        }

        public String moduleStateTitle() {
            return switch (moduleState) {
                case ACTIVE -> initFailed ? "已激活 · 初始化异常" : "已激活";
                case MANAGER_ENABLED_BUT_NOT_LOADED -> "已启用 · 待加载";
                case MANAGER_DISABLED -> "待启用";
                case NO_XPOSED_ENV -> "环境待确认";
                default -> "待确认";
            };
        }

        public boolean moduleActive() {
            return moduleState == ModuleState.ACTIVE;
        }

        public boolean moduleError() {
            return moduleState == ModuleState.MANAGER_DISABLED
                    || (moduleState == ModuleState.ACTIVE && initFailed);
        }

        public int loadedTargetCount() {
            int count = 0;
            for (TargetStatus target : targets) {
                String state = target.summaryState();
                if (ModuleReceiptStore.INITIALIZED.equals(state)
                        || ModuleReceiptStore.LOADED.equals(state)
                        || "PARTIAL".equals(state)) {
                    count++;
                }
            }
            return count;
        }

        public TargetStatus find(String packageName) {
            for (TargetStatus target : targets) {
                if (target.packageName.equals(packageName)) return target;
            }
            return null;
        }
    }

    private LsposedEnvironment() {}

    public static Status inspect(Context context) {
        Context app = context.getApplicationContext();
        if (app == null) app = context;

        boolean manager = installed(app, MANAGER_PACKAGE) || installed(app, LSPD_PACKAGE);
        InstallState moduleInstall = selfInstallState(app);
        String version = versionName(app);
        String bootId = ModuleReceiptStore.currentBootId(app);
        long now = System.currentTimeMillis();

        Map<String, List<ModuleReceiptStore.Receipt>> grouped = new LinkedHashMap<>();
        for (ModuleReceiptStore.Receipt receipt : ModuleReceiptStore.read(app)) {
            if (!EnvironmentTargets.isKnown(receipt.packageName())) continue;
            grouped.computeIfAbsent(EnvironmentTargets.canonical(receipt.packageName()),
                            ignored -> new ArrayList<>())
                    .add(receipt);
        }

        boolean active = false;
        boolean initFailed = false;
        List<TargetStatus> targets = new ArrayList<>();
        for (EnvironmentTargets.Target target : EnvironmentTargets.ALL) {
            List<ProcessStatus> processes = new ArrayList<>();
            for (ModuleReceiptStore.Receipt receipt
                    : grouped.getOrDefault(target.packageName(), List.of())) {
                String state = ModuleReceiptStore.effectiveState(receipt, bootId, version, now);
                if (ModuleReceiptStore.INITIALIZED.equals(state)
                        || ModuleReceiptStore.LOADED.equals(state)
                        || ModuleReceiptStore.INIT_FAILED.equals(state)) {
                    active = true;
                    if (ModuleReceiptStore.INIT_FAILED.equals(state)) initFailed = true;
                }
                processes.add(new ProcessStatus(receipt.processName(), state, receipt.error(),
                        receipt.moduleVersion(), receipt.reportedAt()));
            }
            processes.sort(Comparator.comparingInt((ProcessStatus process) ->
                            process.processName.equals(target.packageName()) ? 0 : 1)
                    .thenComparing(process -> process.processName));
            targets.add(new TargetStatus(target.packageName(), target.label(),
                    installedAny(app, EnvironmentTargets.namesOf(target)), target.required(),
                    processes));
        }

        Boolean managerEnabled = queryManagerModuleEnabled(app, app.getPackageName());
        boolean xposedEnvironment = checkXposedEnvironment();
        ModuleState moduleState = resolveModuleState(
                active, manager, managerEnabled, xposedEnvironment);
        return new Status(manager, moduleInstall,
                resolveFrameworkState(manager, xposedEnvironment), targets, version,
                moduleState, initFailed);
    }

    static FrameworkState resolveFrameworkState(boolean managerInstalled,
                                                boolean xposedEnvironment) {
        if (!xposedEnvironment) return FrameworkState.UNSUPPORTED;
        return managerInstalled ? FrameworkState.CONNECTED : FrameworkState.UNKNOWN;
    }

    static ModuleState resolveModuleState(boolean active, boolean managerInstalled,
                                          Boolean managerEnabled, boolean xposedEnvironment) {
        if (active) return ModuleState.ACTIVE;
        if (Boolean.FALSE.equals(managerEnabled)) return ModuleState.MANAGER_DISABLED;
        if (Boolean.TRUE.equals(managerEnabled)) {
            return ModuleState.MANAGER_ENABLED_BUT_NOT_LOADED;
        }
        if (!managerInstalled && !xposedEnvironment) return ModuleState.NO_XPOSED_ENV;
        return ModuleState.UNKNOWN;
    }

    /**
     * Best-effort auxiliary query. The manager provider is not a stable public API, so every
     * missing method, null result, and exception maps to {@code null} (unknown).
     */
    static Boolean queryManagerModuleEnabled(Context context, String modulePackage) {
        if (context == null || modulePackage == null || modulePackage.isBlank()) return null;
        for (String method : new String[]{"getModuleStatus", "isModuleEnabled"}) {
            Bundle result = callManager(context, method, modulePackage);
            Boolean enabled = enabledFrom(result);
            if (enabled != null) return enabled;
        }
        return listedFrom(callManager(context, "enabledModules", null), modulePackage);
    }

    private static Bundle callManager(Context context, String method, String arg) {
        try {
            return context.getContentResolver().call(
                    Uri.parse(MANAGER_PROVIDER), method, arg, null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Boolean enabledFrom(Bundle bundle) {
        if (bundle == null) return null;
        for (String key : new String[]{"enabled", "isEnabled", "moduleEnabled", "active"}) {
            if (!bundle.containsKey(key)) continue;
            Boolean value = booleanValue(bundle.get(key));
            if (value != null) return value;
        }
        return null;
    }

    private static Boolean listedFrom(Bundle bundle, String modulePackage) {
        if (bundle == null) return null;
        for (String key : new String[]{"enabledModules", "modules", "enabled"}) {
            if (!bundle.containsKey(key)) continue;
            Boolean value = listedValue(bundle.get(key), modulePackage);
            if (value != null) return value;
        }
        return null;
    }

    private static Boolean listedValue(Object value, String modulePackage) {
        if (value instanceof String[] items) {
            for (String item : items) if (modulePackage.equals(item)) return true;
            return false;
        }
        if (value instanceof Collection<?> items) {
            for (Object item : items) if (modulePackage.equals(String.valueOf(item))) return true;
            return false;
        }
        if (value instanceof String text) {
            if (text.isBlank()) return null;
            for (String item : text.split("[\\s,]+")) {
                if (modulePackage.equals(item)) return true;
            }
            return false;
        }
        return null;
    }

    private static Boolean booleanValue(Object value) {
        if (value instanceof Boolean flag) return flag;
        if (value instanceof Number number) return number.intValue() != 0;
        if (value instanceof String text) {
            if ("true".equalsIgnoreCase(text) || "1".equals(text)) return true;
            if ("false".equalsIgnoreCase(text) || "0".equals(text)) return false;
        }
        return null;
    }

    /** Reflection is auxiliary: presence only proves an Xposed-compatible runtime is visible. */
    static boolean checkXposedEnvironment() {
        String[] names = {
                "io.github.libxposed.api.XposedInterface",
                "io.github.libxposed.api.XposedModule",
                "de.robv.android.xposed.XposedBridge"
        };
        ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        ClassLoader ownLoader = LsposedEnvironment.class.getClassLoader();
        for (String name : names) {
            if (classPresent(name, contextLoader) || classPresent(name, ownLoader)) return true;
        }
        return false;
    }

    private static boolean classPresent(String name, ClassLoader loader) {
        if (loader == null) return false;
        try {
            Class.forName(name, false, loader);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static String summaryState(boolean installed, List<ProcessStatus> processes) {
        if (!installed) return "NOT_INSTALLED";
        if (processes == null || processes.isEmpty()) return ModuleReceiptStore.NOT_SEEN;
        boolean initialized = false;
        boolean failed = false;
        boolean loaded = false;
        boolean stale = false;
        for (ProcessStatus process : processes) {
            switch (process.state) {
                case ModuleReceiptStore.INITIALIZED -> initialized = true;
                case ModuleReceiptStore.INIT_FAILED -> failed = true;
                case ModuleReceiptStore.LOADED -> loaded = true;
                case ModuleReceiptStore.STALE -> stale = true;
                default -> { }
            }
        }
        if (initialized && failed) return "PARTIAL";
        if (initialized) return ModuleReceiptStore.INITIALIZED;
        if (failed) return ModuleReceiptStore.INIT_FAILED;
        if (loaded) return ModuleReceiptStore.LOADED;
        if (stale) return ModuleReceiptStore.STALE;
        return ModuleReceiptStore.NOT_SEEN;
    }

    static String processStateTitle(String state) {
        return switch (state == null ? "" : state) {
            case "NOT_INSTALLED" -> "待安装";
            case "PARTIAL" -> "部分进程异常";
            case ModuleReceiptStore.INITIALIZED -> "初始化完成";
            case ModuleReceiptStore.INIT_FAILED -> "初始化异常";
            case ModuleReceiptStore.LOADED -> "已加载";
            case ModuleReceiptStore.STALE -> "回执已过期";
            default -> "等待应用启动";
        };
    }

    public static String displayName(String packageName) {
        return EnvironmentTargets.label(packageName);
    }

    private static InstallState selfInstallState(Context context) {
        try {
            context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return InstallState.INSTALLED;
        } catch (PackageManager.NameNotFoundException missing) {
            return InstallState.NOT_INSTALLED;
        } catch (RuntimeException unknown) {
            return InstallState.UNKNOWN;
        }
    }

    private static String versionName(Context context) {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            return info.versionName == null ? "" : info.versionName;
        } catch (Exception ignored) {
            return "";
        }
    }

    private static boolean installed(Context context, String packageName) {
        try {
            context.getPackageManager().getPackageInfo(packageName, 0);
            return true;
        } catch (PackageManager.NameNotFoundException missing) {
            return false;
        } catch (RuntimeException unknown) {
            return false;
        }
    }

    /** One target can be installed under more than one package name on vendor builds. */
    private static boolean installedAny(Context context, List<String> packageNames) {
        for (String packageName : packageNames) {
            if (installed(context, packageName)) return true;
        }
        return false;
    }

}
