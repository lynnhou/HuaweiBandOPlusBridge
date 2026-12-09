package io.github.huaweiband2oplus.bridge;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

/**
 * Local identity shared by the BLE session and the OPPO Health hook side.
 *
 * <p>The OPPO bridge hook recognises a band by a {@code miband11_} prefixed id and by a MAC
 * shaped value. Huawei's BLE stack already persists a locally administered fake MAC in
 * {@code bandbridge_auth}; we reuse it so the same device stays stable across restarts.</p>
 *
 * <p>Besides the identity, this holds the latest sync metrics as individual keys so the UI
 * can render a real dashboard instead of parsing a multi-line string.</p>
 */
public final class BridgePrefs {
    private static final String FILE = "bridge_prefs";
    private static final String KEY_MAC = "oppo_mac";
    private static final String KEY_DEVICE_ID = "oppo_device_id";

    private BridgePrefs() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** Locally administered MAC (02:xx:xx:xx:xx:xx), persisted once and reused. */
    public static String mac(Context context) {
        SharedPreferences p = prefs(context);
        String mac = p.getString(KEY_MAC, null);
        if (mac != null && !mac.isBlank()) return mac;
        String raw = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        mac = ("02:" + raw.substring(2, 4) + ":" + raw.substring(4, 6) + ":"
                + raw.substring(6, 8) + ":" + raw.substring(8, 10) + ":"
                + raw.substring(10, 12)).toUpperCase(Locale.ROOT);
        p.edit().putString(KEY_MAC, mac).apply();
        return mac;
    }

    /** The synthetic band id OPPO Health expects. */
    public static String deviceId(Context context) {
        SharedPreferences p = prefs(context);
        String id = p.getString(KEY_DEVICE_ID, null);
        if (id != null && id.startsWith("miband11_")) return id;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(mac(context).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            id = "miband11_" + HexFormat.of().formatHex(digest);
        } catch (Exception impossible) {
            throw new IllegalStateException("DEVICE_ID_UNAVAILABLE", impossible);
        }
        p.edit().putString(KEY_DEVICE_ID, id).apply();
        return id;
    }

    public static void setStatus(Context context, String status) {
        prefs(context).edit().putString("status", status).apply();
    }

    public static String status(Context context) {
        return prefs(context).getString("status", "未启动");
    }

    /** Persist one sync round for the dashboard. */
    public static void setMetrics(Context context, String device, int written, int duplicates,
            int failed, int samples, int nights, int pending, long lastDataAt,
            String stage, String error, String headline) {
        prefs(context).edit()
                .putString("device", device)
                .putInt("written", written)
                .putInt("duplicates", duplicates)
                .putInt("failed", failed)
                .putInt("samples", samples)
                .putInt("nights", nights)
                .putInt("pending", pending)
                .putLong("lastDataAt", lastDataAt)
                .putString("stage", stage == null ? "" : stage)
                .putString("error", error == null ? "" : error)
                .putString("headline", headline)
                .putLong("metricsAt", System.currentTimeMillis())
                .apply();
    }

    public static String device(Context context) {
        return prefs(context).getString("device", "");
    }
    public static int written(Context context) { return prefs(context).getInt("written", 0); }
    public static int duplicates(Context context) { return prefs(context).getInt("duplicates", 0); }
    public static int failed(Context context) { return prefs(context).getInt("failed", 0); }
    public static int samples(Context context) { return prefs(context).getInt("samples", 0); }
    public static int nights(Context context) { return prefs(context).getInt("nights", 0); }
    public static int pending(Context context) { return prefs(context).getInt("pending", 0); }
    public static long lastDataAt(Context context) { return prefs(context).getLong("lastDataAt", 0); }
    public static String stage(Context context) { return prefs(context).getString("stage", ""); }
    public static String error(Context context) { return prefs(context).getString("error", ""); }
    public static String headline(Context context) { return prefs(context).getString("headline", ""); }
    public static long metricsAt(Context context) { return prefs(context).getLong("metricsAt", 0); }
}
