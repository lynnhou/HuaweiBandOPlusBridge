// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.data;

import io.github.huaweiband2oplus.bridge.BuildConfig;

/** Build-time public beta deadline. A zero deadline keeps the build unrestricted. */
public final class BetaPolicy {
    public static final long EXPIRES_AT_MS = BuildConfig.BETA_EXPIRES_AT_MS;
    public static final String EXPIRES_TEXT = "2026-12-06 07:30";

    private BetaPolicy() { }

    public static boolean hasDeadline() {
        return EXPIRES_AT_MS > 0L;
    }

    public static boolean expired() {
        return expired(EXPIRES_AT_MS, System.currentTimeMillis());
    }

    static boolean expired(long deadlineMs, long nowMs) {
        return deadlineMs > 0L && nowMs >= deadlineMs;
    }

    public static String expiredMessage() {
        return "公测版本有效期至北京时间 " + EXPIRES_TEXT + "，现已到期，请安装新的测试版本。";
    }
}
