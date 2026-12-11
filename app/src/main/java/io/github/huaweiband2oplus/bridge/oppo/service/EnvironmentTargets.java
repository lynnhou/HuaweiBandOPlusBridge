// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.service;

import java.util.List;
import io.github.huaweiband2oplus.bridge.oppo.HostIdentity;

/** Single source of truth for every package the module can hook. */
public final class EnvironmentTargets {
    public record Target(String packageName, String label, boolean required) {}

    public static final Target MI = new Target(HostIdentity.MI_PACKAGE, "小米运动健康", true);
    public static final Target HEALTH = new Target(HostIdentity.HEALTH_PACKAGE, "OPPO 健康", true);
    public static final Target DEVICES = new Target(HostIdentity.DEVICES_PACKAGE, "设备空间", true);
    public static final Target CLOCK =
            new Target("com.coloros.alarmclock", "时钟", false);
    /** SystemUI keeps the live notice in place. Optional: the bridge works without it. */
    public static final Target SYSTEM_UI =
            new Target("com.android.systemui", "系统界面", false);
    /** 华为运动健康 — 仅在华为运动健康模式下 hook，读取其数据写入 OPPO 健康。 */
    public static final Target HUAWEI_HEALTH =
            new Target("com.huawei.health", "华为运动健康", false);
    /** The installed SystemUI package on ColorOS 17; the vendor prefix lives in its classes. */
    private static final List<String> SYSTEM_UI_PACKAGES =
            List.of("com.android.systemui");

    /** The onboarding page checks the three hosts required by the bridge; clock stays optional. */
    public static final List<Target> REQUIRED = List.of(MI, HEALTH, DEVICES);
    /** Every declared Xposed scope, including existing optional scopes. */
    public static final List<Target> ALL = List.of(MI, HEALTH, DEVICES, CLOCK, SYSTEM_UI, HUAWEI_HEALTH);

    /**
     * Concrete package names a device may run, vendor renames included. A caller check goes through
     * this list, because the target name is the canonical one and not always the installed one.
     */
    public static final List<String> PACKAGES = buildPackages();

    private static List<String> buildPackages() {
        List<String> names = new java.util.ArrayList<>(List.of(
                MI.packageName(), HEALTH.packageName(), DEVICES.packageName(),
                CLOCK.packageName(), HUAWEI_HEALTH.packageName()));
        names.addAll(SYSTEM_UI_PACKAGES);
        return List.copyOf(names);
    }

    private EnvironmentTargets() {}

    public static Target find(String packageName) {
        if (packageName == null) return null;
        for (Target target : ALL) {
            if (target.packageName().equals(packageName)) return target;
        }
        return isSystemUi(packageName) ? SYSTEM_UI : null;
    }

    public static boolean isSystemUi(String packageName) {
        return packageName != null && SYSTEM_UI_PACKAGES.contains(packageName);
    }

    /** Receipts arrive under the package that was actually loaded; status rows use the target name. */
    public static String canonical(String packageName) {
        return isSystemUi(packageName) ? SYSTEM_UI.packageName() : packageName;
    }

    /** The concrete package names that satisfy one target, so an install check sees the alias too. */
    public static List<String> namesOf(Target target) {
        if (target != null && SYSTEM_UI.packageName().equals(target.packageName())) {
            return SYSTEM_UI_PACKAGES;
        }
        return target == null ? List.of() : List.of(target.packageName());
    }

    public static boolean isKnown(String packageName) {
        return find(packageName) != null;
    }

    public static String label(String packageName) {
        Target target = find(packageName);
        return target == null ? packageName : target.label();
    }
}
