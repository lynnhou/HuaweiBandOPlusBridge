// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.data;

import android.content.Context;

/**
 * First-run marker for the welcome flow.
 *
 * <p>The persisted completion marker is the only reason to skip the flow. Installation times are
 * deliberately not used: clearing app data removes the marker but leaves the package manager's
 * original install/update timestamps in place, so an upgrade heuristic would silently skip the
 * welcome flow after a data wipe.</p>
 */
public final class OnboardingState {
    private static final String PREFS = "onboarding";

    private OnboardingState() {}

    public static boolean isDone(Context context) {
        return LocalPrefs.open(context, PREFS).getBoolean("done", false);
    }

    public static void markDone(Context context) {
        LocalPrefs.open(context, PREFS).edit().putBoolean("done", true).commit();
    }

    public static boolean shouldShow(Context context) {
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        return shouldShow(isDone(app));
    }

    static boolean shouldShow(boolean done) {
        return !done;
    }
}
