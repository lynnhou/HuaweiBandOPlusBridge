// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.integration;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.UserManager;
import android.provider.Settings;
import java.io.File;
import java.io.FileNotFoundException;
import io.github.huaweiband2oplus.bridge.oppo.HostIdentity;
import io.github.huaweiband2oplus.bridge.oppo.data.BandCatalog;
import io.github.huaweiband2oplus.bridge.oppo.service.BandLiveService;
import io.github.huaweiband2oplus.bridge.oppo.service.HostKeepAlive;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Device-center projection and authenticated bridge commands. */
public final class DeviceCardProvider extends ContentProvider {
    public static final String AUTHORITY = "io.github.huaweiband2oplus.bridge.oppo.devices";
    public static final Uri URI = Uri.parse("content://" + AUTHORITY + "/device_info_table_new");
    private static final String HOST = "com.heytap.mydevices";
    private static final String HEALTH = "com.heytap.health";
    private static final String SELF_PKG = "io.github.huaweiband2oplus.bridge";
    private static final String[] COLUMNS = {"device_id", "device_mac", "device_data", "authority"};

    @Override public boolean onCreate() { return true; }

    /** Card hooks install in the device-space process. The host is matched by package name, so a cert rotation on a system update still injects. */
    public static boolean matchesInstalledHost(Context context) {
        return HostIdentity.installed(context, HOST);
    }

    private void requireReader() {
        int uid = Binder.getCallingUid();
        if (uid == Process.myUid() || uid == 0 || uid == 2000) return; // self, root, developer shell
        if (!uidHas(uid, HOST) && !uidHas(uid, HEALTH)) throw new SecurityException("DEVICE_CARD_CALLER_NOT_AUTHORIZED");
    }

    private void requireSyncCaller() {
        int uid = Binder.getCallingUid();
        if (uid == Process.myUid()) return;
        if (!uidHas(uid, HEALTH)) throw new SecurityException("DEVICE_SYNC_CALLER_NOT_AUTHORIZED");
    }

    private void requireHealthOrHost() {
        int uid = Binder.getCallingUid();
        if (uid == Process.myUid()) return;
        if (!uidHas(uid, HEALTH) && !uidHas(uid, HOST)) {
            throw new SecurityException("DEVICE_CARD_CALLER_NOT_AUTHORIZED");
        }
    }

    private boolean uidHas(int uid, String packageName) {
        return HostIdentity.uidHas(getContext(), uid, packageName);
    }

    private io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs state() {
        UserManager users = getContext().getSystemService(UserManager.class);
        if (users == null || !users.isUserUnlocked()) throw new IllegalStateException("USER_LOCKED");
        return io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs.open(getContext(), "band-state");
    }


    private static void requireUri(Uri uri) {
        if (!URI.equals(uri)) throw new IllegalArgumentException("UNSUPPORTED_DEVICE_CARD_URI");
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        requireReader();
        requireUri(uri);
        if (sortOrder != null) throw new IllegalArgumentException("UNSUPPORTED_SORT_ORDER");
        String key = null;
        if (selection == null) {
            if (selectionArgs != null && selectionArgs.length != 0) throw new IllegalArgumentException("UNEXPECTED_ARGUMENTS");
        } else {
            if (selectionArgs == null || selectionArgs.length != 1 || selectionArgs[0] == null)
                throw new IllegalArgumentException("INVALID_SELECTION_ARGUMENTS");
            key = switch (selection) {
                case "device_id=?", "device_id = ?" -> "device_id";
                case "device_mac=?", "device_mac = ?" -> "device_mac";
                case "authority=?", "authority = ?" -> "authority";
                default -> throw new IllegalArgumentException("UNSUPPORTED_SELECTION");
            };
        }
        String[] requested = projection == null ? COLUMNS : projection.clone();
        for (String column : requested) {
            if (!isColumn(column)) throw new IllegalArgumentException("UNSUPPORTED_COLUMN");
        }
        MatrixCursor result = new MatrixCursor(requested, 1);
        result.setNotificationUri(getContext().getContentResolver(), URI);
        var state = state();
        if (!state.getBoolean("registered", false)) return result;
        // Always publish the card when registered. No yield logic — in the supported setup
        // (Huawei Health uninstalled) OPPO Health never renders its own card, so the bridge
        // card must stay visible. A stale yield flag from a previous session must not hide it.
        String deviceId = state.getString("deviceId", "");
        if (deviceId == null || deviceId.isBlank()) return result;
        String mac = state.getString("mac", "");
        if (key != null) {
            String actual = switch (key) {
                case "device_id" -> deviceId;
                case "device_mac" -> mac;
                default -> AUTHORITY;
            };
            if (!actual.equals(selectionArgs[0])) return result;
        }
        try {
            JSONObject data = deviceData(state, deviceId, mac, bodyIcon(state));
            MatrixCursor.RowBuilder row = result.newRow();
            for (String column : requested) {
                row.add(switch (column) {
                    case "device_id" -> deviceId;
                    case "device_mac" -> mac;
                    case "device_data" -> data.toString();
                    default -> AUTHORITY;
                });
            }
            return result;
        } catch (JSONException failure) {
            result.close();
            throw new IllegalStateException("DEVICE_CARD_SERIALIZATION_FAILED", failure);
        }
    }

    private static boolean isColumn(String column) {
        for (String allowed : COLUMNS) if (allowed.equals(column)) return true;
        return false;
    }

    private static JSONObject deviceData(io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs state,
            String deviceId, String mac, String icon) throws JSONException {
        boolean connected = state.getBoolean("registered", false) && state.getBoolean("connected", false);
        String connectState = connected ? "CONNECTED" : "DISCONNECTED";
        int battery = state.getInt("battery", -1);
        JSONArray batteries = new JSONArray();
        JSONArray levels = new JSONArray();
        if (battery >= 0 && battery <= 100) {
            batteries.put(new JSONObject().put("batteryType", "SINGLE")
                    .put("value", battery).put("charge", state.getBoolean("charging", false)));
            levels.put(battery);
        }
        JSONObject connection = new JSONObject().put("connectState", connectState)
                .put("coordinationState", "DEFAULT")
                .put("lastConnectTime", connected ? state.getLong("lastUpdateMs", 0) : 0)
                .put("lastDisconnectTime", connected ? 0 : state.getLong("lastUpdateMs", 0));
        JSONObject data = new JSONObject()
                .put("mDeviceId", deviceId)
                .put("mDeviceName", BandCatalog.displayName(
                        shapeModel(state), state.getString("name", "")))
                .put("mMacAddress", mac)
                .put("modelId", "OB19B1")
                // An empty picture URL makes device space use icon_default_device, which looks like a phone.
                // Shape is decided by the real Huawei model, not the fixed OPPO archive id.
                .put("mDeviceType", BandCatalog.spaceType(shapeModel(state)))
                .put("iconUrl", icon)
                .put("mIconUrl", icon)
                .put("icon2DUrl", icon)
                .put("mIcon2DUrl", icon)
                .put("mBatteryInfoList", batteries)
                .put("mBatteryList", levels)
                .put("connection", connection)
                .put("mConnectState", connectState)
                .put("mAuthority", AUTHORITY)
                .put("isActive", connected)
                .put("cardStyle", 1)
                .put("timestamp", state.getLong("lastUpdateMs", 0))
                .put("versionCode", 1L)
                .put("feature", 0)
                .put("linkageVersion", 0)
                .put("autoSwitch", false)
                .put("revision", state.getLong("revision", 0));
        return data;
    }

    private static volatile boolean sessionYield;
    static final long YIELD_LEASE_MS = 10 * 60_000L;
    static final long YIELD_RENEW_MIN_MS = 30_000L;
    /** The device-space card list is authoritative while it is being rendered. */
    static final long HEALTH_SEEN_LEASE_MS = 5 * 60_000L;
    static final long HEALTH_RENEW_MIN_MS = 30_000L;

    private boolean spaceYielded() {
        int bootCount = currentBootCount(getContext());
        try {
            var space = io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs.open(getContext(), "space-card");
            // If Health has NOT confirmed a fresh card, never yield — the bridge card must stay.
            // A stale yield flag from a previous boot/session must not hide the card.
            if (!healthCardConfirmedFresh()) {
                sessionYield = false;
                space.edit().putBoolean("yield", false).putLong("yieldAtMs", 0L).commit();
                return false;
            }
            return yielded(space, bootCount, android.os.SystemClock.elapsedRealtime());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /**
     * Only yield when Health has positively reported a real SDK card within the last two
     * minutes. A stale "yield" flag, a lone database row, or an old healthPresent lease must
     * not make device space empty. In the supported setup Huawei Health is uninstalled and
     * Health often never renders its own card, so the bridge card must stay visible.
     */
    private boolean healthCardConfirmedFresh() {
        try {
            var space = io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs.open(getContext(), "space-card");
            boolean present = space.getBoolean("healthPresent", false);
            long atMs = space.getLong("healthAtMs", 0L);
            long now = android.os.SystemClock.elapsedRealtime();
            return present && atMs > 0 && now >= atMs && (now - atMs) < 2 * 60_000L;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** The list or a real SDK card must be recent; a Health database row alone is not evidence. */
    static boolean yielded(io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs space,
                           int bootCount, long nowMs) {
        if (SpaceYield.listPresent(space.getBoolean("healthPresent", false),
                space.getLong("healthAtMs", 0L), nowMs, HEALTH_SEEN_LEASE_MS)) {
            return true;
        }
        if (bootCount < 0) return sessionYield;
        return SpaceYield.shouldYield(
                space.getBoolean("yield", false), space.getInt("bootCount", -1), bootCount,
                space.getLong("yieldAtMs", 0L), nowMs, YIELD_LEASE_MS);
    }

    static final class SpaceYield {
        private SpaceYield() {}

        static boolean shouldYield(boolean yield, int storedBootCount, int currentBootCount,
                                   long yieldAtMs, long nowMs, long leaseMs) {
            return yield && currentBootCount >= 0 && storedBootCount == currentBootCount
                    && yieldAtMs > 0 && nowMs >= yieldAtMs && nowMs - yieldAtMs <= leaseMs;
        }

        static boolean listPresent(boolean present, long atMs, long nowMs, long leaseMs) {
            return present && atMs > 0 && nowMs >= atMs && nowMs - atMs <= leaseMs;
        }

        static boolean writtenBefore(long atMs, long sinceMs) {
            return atMs > 0 && (sinceMs <= 0 || atMs < sinceMs);
        }
    }

    private static int currentBootCount(Context context) {
        if (context == null) return -1;
        try {
            return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        } catch (RuntimeException ignored) {
            return -1;
        }
    }

    /** The real Huawei model (raw BLE code or Chinese name) when present, else the archive id. */
    private static String shapeModel(io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs state) {
        String raw = state.getString("rawModel", "");
        if (!raw.isEmpty()) return raw;
        String name = state.getString("name", "");
        return name.isEmpty() ? state.getString("modelId", "") : name;
    }

    /**
     * Bundled Huawei device render exposed as an {@code android.resource://} URI.
     *
     * <p>The previous private-file {@code content://} URI depended on an async asset copy and
     * on the Health process passing our {@code openFile()} caller check. Any race or stale
     * cache left Health showing its own default (wrong) picture. A resource URI is available
     * the instant the APK is installed, survives in-place updates, and Glide in the Health
     * process resolves it directly. The shape is chosen from the real Huawei model.</p>
     */
    private static String resourceIcon(
            io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs state) {
        return "android.resource://" + SELF_PKG + "/drawable/"
                + BandCatalog.deviceImage(shapeModel(state));
    }

    @Override public String getType(Uri uri) {
        requireReader();
        if (imagePath(uri)) return "image/png";
        requireUri(uri);
        return "vnd.android.cursor.dir/vnd." + AUTHORITY + ".device_info";
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!imagePath(uri)) throw new FileNotFoundException("UNSUPPORTED_DEVICE_CARD_URI");
        if (mode != null && !mode.startsWith("r")) throw new FileNotFoundException("DEVICE_IMAGE_READ_ONLY");
        requireReader();
        File file = io.github.huaweiband2oplus.bridge.oppo.data.DeviceImageStore.file(getContext());
        if (file == null) throw new FileNotFoundException("DEVICE_IMAGE_MISSING");
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private static boolean imagePath(Uri uri) {
        if (uri == null || !AUTHORITY.equals(uri.getAuthority())) return false;
        java.util.List<String> segments = uri.getPathSegments();
        if (segments.size() == 1 && "device_image".equals(segments.get(0))) return true;
        return segments.size() == 2 && "device_image".equals(segments.get(0))
                && segments.get(1).endsWith(".png");
    }

    private String bodyIcon(io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs state) {
        // Use the device space's own drawable resources — always accessible.
        // Our package's resource URIs are not loadable by the device space process.
        String model = shapeModel(state);
        boolean isWatch = io.github.huaweiband2oplus.bridge.oppo.data.BandCatalog.watchForm(model);
        return isWatch
                ? "android.resource://com.heytap.mydevices/drawable/default_watch"
                : "android.resource://com.heytap.mydevices/drawable/default_wristband";
    }

    /** Stable bundled-resource URI handed to the Health hook (Glide loads it directly). */
    static String imageUri(Context context,
            io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs state) {
        if (state == null || !state.getBoolean("registered", false)) return "";
        return resourceIcon(state);
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        requireReader();
        throw new SecurityException("DEVICE_CARD_READ_ONLY");
    }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        requireReader();
        throw new SecurityException("DEVICE_CARD_READ_ONLY");
    }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) {
        requireReader();
        throw new SecurityException("DEVICE_CARD_READ_ONLY");
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if ("forceCardRefresh".equals(method)) {
            // Clear any stale yield/health flags so the card is always visible when registered.
            requireReader();
            long identity = Binder.clearCallingIdentity();
            try {
                sessionYield = false;
                var space = io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs.open(getContext(), "space-card");
                space.edit()
                        .putBoolean("yield", false)
                        .putLong("yieldAtMs", 0L)
                        .putBoolean("healthPresent", false)
                        .putLong("healthAtMs", 0L)
                        .commit();
                getContext().getContentResolver().notifyChange(URI, null);
                // Also nudge the device space process with the refresh broadcasts.
                String[] actions = {
                        "oplus.devicecards.action.DEVICE_INFO",
                        "oplus.devicecards.action.REFRESH_DEVICE_INFO",
                        "oplus.devicecards.action.DEVICE_INFO_CHANGED"
                };
                for (String action : actions) {
                    try {
                        android.content.Intent intent = new android.content.Intent(action)
                                .setPackage(HOST)
                                .addFlags(android.content.Intent.FLAG_RECEIVER_REGISTERED_ONLY);
                        getContext().sendBroadcast(intent);
                    } catch (Throwable ignored) { }
                }
                Bundle result = new Bundle();
                result.putBoolean("ok", true);
                return result;
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
        if ("requestSync".equals(method)) {
            requireSyncCaller();
            long identity = Binder.clearCallingIdentity();
            try {
                Bundle result = new Bundle();
                // Service admission checks registration/ownership without root or Bluetooth work here.
                result.putString("status", BandLiveService.requestSync(getContext()));
                return result;
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
        if ("spaceYield".equals(method)) {
            requireSyncCaller();
            boolean yield = extras != null && extras.getBoolean("yield");
            long identity = Binder.clearCallingIdentity();
            try {
                int bootCount = currentBootCount(getContext());
                if (bootCount < 0) {
                    if (sessionYield == yield) return Bundle.EMPTY;
                    sessionYield = yield;
                    getContext().getContentResolver().notifyChange(URI, null);
                    return Bundle.EMPTY;
                }
                var space = io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs.open(getContext(), "space-card");
                long now = android.os.SystemClock.elapsedRealtime();
                boolean stored = space.getBoolean("yield", false);
                long storedAt = space.getLong("yieldAtMs", 0L);
                boolean current = SpaceYield.shouldYield(stored,
                        space.getInt("bootCount", -1), bootCount, storedAt, now, YIELD_LEASE_MS);
                if (!yield && !stored && storedAt == 0L) {
                    return Bundle.EMPTY;
                }
                // A live lease is refreshed by Health, but not on every snapshot. Skip the write
                // when the stored lease is still recent.
                if (yield && current && now - storedAt < YIELD_RENEW_MIN_MS) return Bundle.EMPTY;
                boolean changed = stored != yield || current != yield;
                space.edit()
                        .putBoolean("yield", yield)
                        .putInt("bootCount", bootCount)
                        .putLong("yieldAtMs", yield ? now : 0L)
                        .commit();
                if (changed) getContext().getContentResolver().notifyChange(URI, null);
                return Bundle.EMPTY;
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
        if ("spaceSessionReset".equals(method)) {
            requireHealthOrHost();
            long sinceMs = extras == null ? 0L : extras.getLong("sinceMs", 0L);
            long identity = Binder.clearCallingIdentity();
            try {
                var space = io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs.open(getContext(), "space-card");
                long now = android.os.SystemClock.elapsedRealtime();
                int bootCount = currentBootCount(getContext());
                boolean before = yielded(space, bootCount, now);
                long healthAtMs = space.getLong("healthAtMs", 0L);
                long yieldAtMs = space.getLong("yieldAtMs", 0L);
                boolean healthStale = SpaceYield.writtenBefore(healthAtMs, sinceMs);
                boolean yieldStale = SpaceYield.writtenBefore(yieldAtMs, sinceMs);
                android.util.Log.i("OplusBandBridge", "DEVICE_CARD_SESSION_VALUES since=" + sinceMs
                        + " healthAt=" + healthAtMs + " yieldAt=" + yieldAtMs
                        + " healthStale=" + healthStale + " yieldStale=" + yieldStale);
                if (healthStale) {
                    space.edit()
                            .putBoolean("healthPresent", false)
                            .putLong("healthAtMs", 0L)
                            .commit();
                }
                if (yieldStale) {
                    sessionYield = false;
                    space.edit()
                            .putBoolean("yield", false)
                            .putLong("yieldAtMs", 0L)
                            .commit();
                }
                if (before != yielded(space, bootCount, now)) {
                    getContext().getContentResolver().notifyChange(URI, null);
                }
                Bundle result = new Bundle();
                result.putBoolean("cleared", healthStale || yieldStale);
                return result;
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
        if ("spaceHealthCard".equals(method)) {
            requireHealthOrHost();
            boolean present = extras != null && extras.getBoolean("present");
            long identity = Binder.clearCallingIdentity();
            try {
                var space = io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs.open(getContext(), "space-card");
                long now = android.os.SystemClock.elapsedRealtime();
                boolean stored = space.getBoolean("healthPresent", false);
                long storedAt = space.getLong("healthAtMs", 0L);
                int bootCount = currentBootCount(getContext());
                boolean before = yielded(space, bootCount, now);
                if (stored == present && storedAt > 0 && now >= storedAt
                        && now - storedAt < HEALTH_RENEW_MIN_MS) {
                    return Bundle.EMPTY;
                }
                space.edit()
                        .putBoolean("healthPresent", present)
                        .putLong("healthAtMs", now)
                        .commit();
                if (before != yielded(space, bootCount, now)) {
                    getContext().getContentResolver().notifyChange(URI, null);
                }
                return Bundle.EMPTY;
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
        requireReader();
        if (!"bandDisplay".equals(method)) throw new SecurityException("DEVICE_CARD_READ_ONLY");
        HostKeepAlive.ensureBridge(getContext());
        var state = state();
        Bundle display = new Bundle();
        boolean registered = state.getBoolean("registered", false);
        String modelId = state.getString("modelId", "");
        display.putBoolean("registered", registered);
        display.putString("name", BandCatalog.displayName(
                shapeModel(state), state.getString("name", "")));
        display.putString("deviceId", state.getString("deviceId", ""));
        display.putString("mac", state.getString("mac", ""));
        display.putString("modelId", modelId);
        display.putString("firmware", state.getString("verifiedFirmware", ""));
        display.putString("hardware", state.getString("verifiedHardware", ""));
        display.putBoolean("connected", registered && state.getBoolean("connected", false));
        display.putInt("battery", state.getInt("battery", -1));
        display.putBoolean("charging", state.getBoolean("charging", false));
        display.putLong("stepsToday", state.getLong("stepsToday", -1));
        display.putInt("heartRate", state.getInt("heartRate", -1));
        display.putLong("registeredAtMs", state.getLong("registeredAtMs", 0));
        display.putLong("lastSyncAtMs", state.getLong("lastSyncAtMs", 0));
        display.putLong("heartRateAtMs", state.getLong("heartRateAtMs", 0));
        display.putLong("stepsAtMs", state.getLong("stepsAtMs", 0));
        display.putLong("lastUpdateMs", state.getLong("lastUpdateMs", 0));
        display.putLong("revision", state.getLong("revision", 0));
        display.putString("imageUri", imageUri(getContext(), state));
        // The MyDevices-space hook asks for the bundled Huawei render bytes while it has
        // no icon file for this device/model; it persists them into MyDevices' own cache
        // dir so the host FileProvider + icon converter can serve the real band shape.
        if (registered && extras != null && extras.getBoolean("needIcon")) {
            byte[] png = deviceImagePng();
            if (png != null && png.length > 64) {
                display.putByteArray("iconPng", png);
            }
        }
        return display;
    }

    /** Bundled Huawei render bytes for the MyDevices-space hook, or null when unavailable. */
    private byte[] deviceImagePng() {
        try {
            File file = io.github.huaweiband2oplus.bridge.oppo.data.DeviceImageStore.file(getContext());
            if (file == null || !file.isFile() || file.length() <= 64 || file.length() > 220 * 1024) {
                return null;
            }
            try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
                byte[] all = out.toByteArray();
                return all.length == file.length() ? all : null;
            }
        } catch (Exception | OutOfMemoryError unavailable) {
            return null;
        }
    }
}
