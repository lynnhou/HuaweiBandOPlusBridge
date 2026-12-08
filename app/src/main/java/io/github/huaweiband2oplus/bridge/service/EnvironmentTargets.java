package io.github.huaweiband2oplus.bridge.service;

import java.util.Set;

/**
 * Known host package names for LSPosed scope selection.
 */
public final class EnvironmentTargets {
    private EnvironmentTargets() {}

    public static final String HEALTH_PACKAGE = "com.heytap.health";
    public static final String DEVICES_PACKAGE = "com.heytap.mydevices";
    public static final String ALARM_CLOCK = "com.coloros.alarmclock";

    private static final Set<String> KNOWN = Set.of(
            HEALTH_PACKAGE,
            DEVICES_PACKAGE,
            ALARM_CLOCK
    );

    public static boolean isKnown(String pkg) {
        return KNOWN.contains(pkg);
    }
}
