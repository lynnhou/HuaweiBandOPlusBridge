// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.data;

import android.content.Context;
import android.os.SystemClock;
import android.provider.Settings;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.json.JSONObject;

/**
 * Stores the load receipts sent by the module inside each host process.
 *
 * <p>A receipt proves what happened inside that process during the current boot. It never claims
 * that the LSPosed enable switch or the user's scope selection can be read from the app side.</p>
 */
public final class ModuleReceiptStore {
    public static final String LOADED = "LOADED";
    public static final String INITIALIZED = "INITIALIZED";
    public static final String INIT_FAILED = "INIT_FAILED";
    public static final String NOT_SEEN = "NOT_SEEN";
    public static final String STALE = "STALE";

    private static final String PREFS = "module-receipts";
    private static final String KEY = "receipts";
    private static final long MAX_AGE_MS = 72L * 60L * 60L * 1000L;
    private static final long FUTURE_TOLERANCE_MS = 60_000L;
    private static final Object LOCK = new Object();

    public record Receipt(String packageName, String processName, String state,
                          String moduleVersion, String bootId, long reportedAt, String error) {}

    private ModuleReceiptStore() {}

    public static void save(Context context, Receipt receipt) {
        if (receipt == null || receipt.packageName() == null || receipt.packageName().isBlank()) {
            return;
        }
        Context app = application(context);
        if (app == null) return;
        synchronized (LOCK) {
            LocalPrefs prefs = LocalPrefs.open(app, PREFS);
            JSONObject all = parse(prefs.getString(KEY, ""));
            String state = normalizedState(receipt.state());
            if (state.isBlank()) return;
            JSONObject row = new JSONObject();
            try {
                row.put("package", receipt.packageName());
                row.put("process", clean(receipt.processName(), 160));
                row.put("state", state);
                row.put("version", clean(receipt.moduleVersion(), 64));
                row.put("boot", clean(receipt.bootId(), 64));
                row.put("at", receipt.reportedAt());
                row.put("error", clean(receipt.error(), 200));
                all.put(receipt.packageName() + "|" + clean(receipt.processName(), 160), row);
                prefs.edit().putString(KEY, all.toString()).apply();
            } catch (Exception ignored) {
                // A receipt is diagnostic data; never let a storage failure affect the hook.
            }
        }
    }

    public static List<Receipt> read(Context context) {
        Context app = application(context);
        if (app == null) return List.of();
        synchronized (LOCK) {
            return parseList(LocalPrefs.open(app, PREFS).getString(KEY, ""));
        }
    }

    public static String currentBootId(Context context) {
        Context app = application(context);
        if (app == null) return "";
        try {
            int count = Settings.Global.getInt(app.getContentResolver(),
                    Settings.Global.BOOT_COUNT, -1);
            if (count >= 0) return "boot-" + count;
        } catch (RuntimeException ignored) {
            // Fall through to the elapsed-time identity.
        }
        // Fallback: only used when BOOT_COUNT is unavailable. The two clocks are read a few
        // milliseconds apart, so a coarse wall-clock bucket keeps the identity stable across
        // provider and UI reads within one boot. If the user moves the system clock by more than
        // ten minutes, the identity changes and receipts show as STALE; that false positive is
        // acceptable because this fallback is rare.
        long bootWallClock = System.currentTimeMillis() - SystemClock.elapsedRealtime();
        return "elapsed-" + (bootWallClock / 600_000L);
    }

    /**
     * Effective state at read time. Receipts from another boot, from an older module version, or
     * older than the freshness window are stale instead of being shown as currently loaded.
     */
    public static String effectiveState(Receipt receipt, String bootId,
                                        String currentVersion, long now) {
        if (receipt == null) return NOT_SEEN;
        if (bootId == null || bootId.isBlank() || !bootId.equals(receipt.bootId())) return STALE;
        if (currentVersion != null && !currentVersion.isBlank()
                && receipt.moduleVersion() != null && !receipt.moduleVersion().isBlank()
                && !currentVersion.equals(receipt.moduleVersion())) return STALE;
        long age = now - receipt.reportedAt();
        if (age > MAX_AGE_MS || age < -FUTURE_TOLERANCE_MS) return STALE;
        String state = normalizedState(receipt.state());
        return state.isBlank() ? NOT_SEEN : state;
    }

    private static Context application(Context context) {
        if (context == null) return null;
        Context app = context.getApplicationContext();
        return app == null ? context : app;
    }

    private static JSONObject parse(String encoded) {
        if (encoded == null || encoded.isBlank()) return new JSONObject();
        try {
            return new JSONObject(encoded);
        } catch (Exception malformed) {
            return new JSONObject();
        }
    }

    private static List<Receipt> parseList(String encoded) {
        JSONObject all = parse(encoded);
        List<Receipt> out = new ArrayList<>();
        var keys = all.keys();
        while (keys.hasNext()) {
            JSONObject row = all.optJSONObject(keys.next());
            if (row == null) continue;
            String pkg = row.optString("package", "");
            if (pkg.isBlank()) continue;
            String state = normalizedState(row.optString("state", ""));
            if (state.isBlank()) continue;
            out.add(new Receipt(pkg,
                    row.optString("process", pkg),
                    state,
                    row.optString("version", ""),
                    row.optString("boot", ""),
                    row.optLong("at", 0L),
                    row.optString("error", "")));
        }
        out.sort(Comparator.comparingLong(Receipt::reportedAt));
        return out;
    }

    private static String normalizedState(String state) {
        String value = state == null ? "" : state.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (value) {
            case INITIALIZED, INIT_FAILED, LOADED -> value;
            default -> "";
        };
    }

    private static String clean(String value, int limit) {
        if (value == null) return "";
        String oneLine = value.replace('\n', ' ').replace('\r', ' ').trim();
        return oneLine.length() <= limit ? oneLine : oneLine.substring(0, limit);
    }
}
