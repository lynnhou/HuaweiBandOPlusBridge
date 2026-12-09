// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.hook;

import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.HookRuntime;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XC_MethodHook;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XposedBridge;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XposedHelpers;
import io.github.huaweiband2oplus.bridge.oppo.integration.DeviceCardProvider;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/**
 * Lock-screen 1x1 cards read UMS, and UMS reads health
 * {@code open/heartRate} ({@code lastHeartRate} JSON) and {@code open/sportData}.
 * A connected band has to answer those two queries the way an OPPO watch does.
 */
final class OHealthLockCardHook {
    private static final String HEART = "content://com.heytap.health.sporthealthprovider/open/heartRate";
    private static final String SPORT = "content://com.heytap.health.sporthealthprovider/assistantScreen/sport";
    /** Adapters that own the provider's public shapes. Individual class names are obfuscated. */
    private static final String ADAPTER_PREFIX = "com.heytap.health.core.provider.adapter";
    /** Readable build name, then the short name the shipped build uses for the same adapter. */
    private static final String SHIPPED_SPORT_ADAPTER =
            "com.heytap.health.core.provider.adapter.open.SportDataAdapter";
    private static final String SHIPPED_SPORT_ADAPTER_SHORT =
            "com.heytap.health.core.provider.adapter.open.y";
    static final long FALLBACK_CACHE_MS = 5_000L;

    private static volatile Context app;
    private static final Object FALLBACK_LOCK = new Object();
    private static volatile FallbackCache fallbackCache;

    record FallbackCache(Bundle band, long atMs) {
        boolean fresh(long nowMs, long ttlMs) {
            return atMs >= 0 && nowMs >= atMs && (nowMs - atMs) < ttlMs;
        }
    }

    private OHealthLockCardHook() {}

    static void install(Context context, ClassLoader loader) {
        if (context != null) app = context.getApplicationContext();
        XC_MethodHook heartHook = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                param.setResult(heart((Cursor) param.getResult()));
            }
        };
        XC_MethodHook stepHook = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                param.setResult(steps((Cursor) param.getResult()));
            }
        };
        // The home card asks an adapter for a Bundle instead of reading the provider's cursor.
        // The class name is obfuscated in some builds, so every candidate declaring the shape is tried.
        // Overriding the Bundle here keeps the phone's own stats in the database untouched.
        XC_MethodHook bundleHook = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                param.setResult(sport((Bundle) param.getResult()));
            }
        };
        hookSportBundle(loader, bundleHook);
        try {
            XposedHelpers.findAndHookMethod(
                    "com.heytap.health.core.provider.adapter.open.HeartRateAdapter", loader,
                    "query", String[].class, String.class, String[].class, String.class, heartHook);
            XposedHelpers.findAndHookMethod(
                    "com.heytap.health.core.provider.adapter.open.SportDataAdapter", loader,
                    "query", String[].class, String.class, String[].class, String.class, stepHook);
        } catch (Throwable renamed) {
            XposedHelpers.findAndHookMethod(
                    "com.heytap.health.core.provider.adapter.open.c", loader,
                    "e", String.class, String.class, String[].class, heartHook);
            XposedHelpers.findAndHookMethod(
                    "com.heytap.health.core.provider.adapter.open.y", loader,
                    "e", String.class, String.class, String[].class, stepHook);
        }
    }

    /**
     * Hooks the adapter method that hands the home card its Bundle. The shipped class is
     * {@code adapter.open.y} with a no-arg {@code u()}; other builds keep the readable name and pass
     * a Context. Both shapes are matched by signature so a rename does not drop the hook.
     */
    private static void hookSportBundle(ClassLoader loader, XC_MethodHook hook) {
        // The host installs hooks before any Application exists, so the known names go first and
        // the dex scan only runs when neither of them is present.
        int hooked = hookSportBundleIn(loader, SHIPPED_SPORT_ADAPTER_SHORT, hook);
        hooked += hookSportBundleIn(loader, SHIPPED_SPORT_ADAPTER, hook);
        if (hooked > 0) return;
        Context context = app;
        if (context == null) {
            context = currentApplication();
            if (context != null) app = context;
        }
        if (context == null) {
            HookRuntime.log("OHEALTH_HOME_STEP_READ_UNHOOKED no-context");
            return;
        }
        for (String name : adapterClassNames(context)) {
            hooked += hookSportBundleIn(loader, name, hook);
        }
        if (hooked == 0) HookRuntime.log("OHEALTH_HOME_STEP_READ_UNHOOKED no-candidate");
    }

    /** Hooks the Bundle-returning adapter methods this class declares. Returns how many were bound. */
    private static int hookSportBundleIn(ClassLoader loader, String name, XC_MethodHook hook) {
        Class<?> type;
        try {
            type = Class.forName(name, false, loader);
        } catch (Throwable absent) {
            return 0;
        }
        int hooked = 0;
        for (Method method : type.getDeclaredMethods()) {
            if (method.isSynthetic() || Modifier.isAbstract(method.getModifiers())) continue;
            if (method.getReturnType() != Bundle.class) continue;
            Class<?>[] params = method.getParameterTypes();
            boolean shape = params.length == 0
                    || params.length == 1 && params[0] == Context.class;
            if (!shape) continue;
            try {
                XposedBridge.hookMethod(method, hook);
                hooked++;
                HookRuntime.log("OHEALTH_HOME_STEP_READ_HOOKED " + name + "#" + method.getName()
                        + "/" + params.length);
            } catch (Throwable failed) {
                HookRuntime.log("OHEALTH_HOME_STEP_READ_HOOK_FAIL " + name);
            }
        }
        return hooked;
    }

    /** Declared adapter classes in the host apk, or the shipped pair when the dex read fails. */
    private static List<String> adapterClassNames(Context context) {
        List<String> found = new ArrayList<>();
        ApplicationInfo info = context.getApplicationInfo();
        List<String> apks = new ArrayList<>();
        if (info.sourceDir != null) apks.add(info.sourceDir);
        if (info.splitSourceDirs != null) {
            for (String split : info.splitSourceDirs) apks.add(split);
        }
        for (String apk : apks) {
            try {
                for (String name : DexAnchors.classNames(apk)) {
                    if (name.startsWith(ADAPTER_PREFIX) && name.indexOf('$') < 0) found.add(name);
                }
            } catch (Throwable unreadable) {
                HookRuntime.log("OHEALTH_HOME_STEP_READ_UNREADABLE "
                        + unreadable.getClass().getSimpleName());
            }
        }
        if (found.isEmpty()) {
            HookRuntime.log("OHEALTH_HOME_STEP_READ_NO_DEX using defaults");
            found.add(SHIPPED_SPORT_ADAPTER);
            found.add(SHIPPED_SPORT_ADAPTER_SHORT);
        }
        return found;
    }

    /** The host application when a child process installs before any context reached us. */
    private static Context currentApplication() {
        try {
            Object current = Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            if (current instanceof Context ready) {
                Context context = ready.getApplicationContext();
                return context == null ? ready : context;
            }
        } catch (Throwable unavailable) {
            HookRuntime.log("OHEALTH_HOME_STEP_READ_NO_CONTEXT "
                    + unavailable.getClass().getSimpleName());
        }
        return null;
    }

    static void notifyCards(Context context) {
        fallbackCache = null;
        if (context == null) return;
        try {
            context.getContentResolver().notifyChange(Uri.parse(HEART), null);
            context.getContentResolver().notifyChange(Uri.parse(SPORT), null);
        } catch (Throwable failure) {
            HookRuntime.log("OHEALTH_LOCK_CARD_NOTIFY " + failure.getClass().getSimpleName());
        }
    }

    static String heartPayload(int heart, long at) {
        return "{\"value\":" + heart + ",\"timeStamp\":" + at + "}";
    }

    /** True when the band sample should replace the row the provider already built. */
    static boolean newerHeart(String existing, long at) {
        if (at <= 0) return false;
        if (existing == null || existing.isBlank()) return true;
        try {
            return at > new JSONObject(existing).optLong("timeStamp", 0);
        } catch (org.json.JSONException invalid) {
            return true;
        }
    }

    /**
     * The band owns the step count, so its reading is shown as-is rather than merged with the
     * provider's phone aggregate. A {@code max} here kept the lock card on the larger phone number
     * while the home card showed the band's, which is how the two surfaces disagreed.
     */
    static long stepToShow(long shown, long band) {
        if (band <= 0 || band > 200_000L) return shown;
        return band;
    }

    private static Bundle band() {
        Bundle shown = OHealthDeviceHook.registeredSnapshot();
        if (shown != null) return shown;
        Context context = app;
        if (context == null) return null;
        long now = android.os.SystemClock.elapsedRealtime();
        FallbackCache cached = fallbackCache;
        if (cached != null && cached.fresh(now, FALLBACK_CACHE_MS)) {
            return cached.band() == null ? null : new Bundle(cached.band());
        }
        synchronized (FALLBACK_LOCK) {
            now = android.os.SystemClock.elapsedRealtime();
            cached = fallbackCache;
            if (cached != null && cached.fresh(now, FALLBACK_CACHE_MS)) {
                return cached.band() == null ? null : new Bundle(cached.band());
            }
            Bundle fetched = fetchBandDisplay(context);
            fallbackCache = new FallbackCache(fetched, android.os.SystemClock.elapsedRealtime());
            return fetched == null ? null : new Bundle(fetched);
        }
    }

    private static Bundle fetchBandDisplay(Context context) {
        long token = Binder.clearCallingIdentity();
        try {
            Bundle result = context.getContentResolver().call(DeviceCardProvider.URI, "bandDisplay", null, null);
            if (result == null || !result.getBoolean("registered", false)) return null;
            return new Bundle(result);
        } catch (Throwable failure) {
            HookRuntime.log("OHEALTH_LOCK_BAND " + failure.getClass().getSimpleName());
            return null;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static Cursor heart(Cursor original) {
        Bundle band = band();
        if (band == null) {
            HookRuntime.log("OHEALTH_LOCK_HEART no-band");
            return rewind(original);
        }
        int rate = band.getInt("heartRate", -1);
        long at = band.getLong("heartRateAtMs", 0);
        if (rate < 40 || rate > 220) return rewind(original);
        String existing = column(original, "lastHeartRate");
        if (!newerHeart(existing, at)) return rewind(original);
        MatrixCursor out = new MatrixCursor(new String[] {"lastHeartRate"}, 1);
        out.addRow(new Object[] {heartPayload(rate, at)});
        if (original != null) original.close();
        HookRuntime.log("OHEALTH_LOCK_HEART served");
        return out;
    }

    private static Cursor steps(Cursor original) {
        Bundle band = band();
        if (band == null || original == null) return rewind(original);
        if (!OHealthStepWriter.sameLocalDay(band.getLong("stepsAtMs", 0),
                System.currentTimeMillis(), java.time.ZoneId.systemDefault())) return rewind(original);
        if (!original.moveToFirst()) return rewind(original);
        int index = original.getColumnIndex("step");
        if (index < 0) return rewind(original);
        long shown = readLong(original, index);
        long next = stepToShow(shown, band.getLong("stepsToday", -1));
        if (next == shown) return rewind(original);
        String[] names = original.getColumnNames();
        MatrixCursor out = new MatrixCursor(names, original.getCount());
        do {
            Object[] row = new Object[names.length];
            for (int i = 0; i < names.length; i++) {
                row[i] = i == index ? next : cell(original, i);
            }
            out.addRow(row);
        } while (original.moveToNext());
        Bundle extras = original.getExtras();
        if (extras != null) out.setExtras(new Bundle(extras));
        original.close();
        return out;
    }

    private static Cursor rewind(Cursor cursor) {
        if (cursor != null) cursor.moveToPosition(-1);
        return cursor;
    }

    /**
     * The home card reads today's total from this Bundle, which OPPO fills with the phone's own
     * aggregate. Replacing {@code step} here shows the band's total without touching the database,
     * so the phone's own pedometer history keeps its numbers.
     */
    static Bundle sport(Bundle original) {
        if (original == null) return null;
        Bundle band = band();
        if (band == null) return original;
        long next = sportStep(original.getLong("step", -1), band.getLong("stepsToday", -1),
                band.getLong("stepsAtMs", 0), System.currentTimeMillis(), java.time.ZoneId.systemDefault());
        if (next < 0) return original;
        Bundle out = new Bundle(original);
        out.putLong("step", next);
        HookRuntime.log("OHEALTH_HOME_STEP_READ shown=" + original.getLong("step", -1) + " band=" + next);
        return out;
    }

    /** The step the home card should read, or {@code -1} when the Bundle it already holds stands. */
    static long sportStep(long shown, long band, long bandAtMs, long nowMs, java.time.ZoneId zone) {
        if (!OHealthStepWriter.publishSteps(0, band)) return -1;
        if (!OHealthStepWriter.sameLocalDay(bandAtMs, nowMs, zone)) return -1;
        long next = stepToShow(shown, band);
        return next == shown ? -1 : next;
    }

    private static String column(Cursor cursor, String name) {
        if (cursor == null || !cursor.moveToFirst()) return "";
        int index = cursor.getColumnIndex(name);
        if (index < 0 || cursor.isNull(index)) return "";
        String value = cursor.getString(index);
        return value == null ? "" : value;
    }

    private static long readLong(Cursor cursor, int index) {
        if (cursor.isNull(index)) return 0;
        return switch (cursor.getType(index)) {
            case Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index);
            case Cursor.FIELD_TYPE_FLOAT -> (long) cursor.getDouble(index);
            case Cursor.FIELD_TYPE_STRING -> parse(cursor.getString(index));
            default -> 0;
        };
    }

    private static long parse(String value) {
        try {
            return value == null || value.isBlank() ? 0 : Long.parseLong(value.trim());
        } catch (NumberFormatException invalid) {
            return 0;
        }
    }

    private static Object cell(Cursor cursor, int index) {
        if (cursor.isNull(index)) return null;
        return switch (cursor.getType(index)) {
            case Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index);
            case Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index);
            case Cursor.FIELD_TYPE_STRING -> cursor.getString(index);
            case Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(index);
            default -> null;
        };
    }
}
