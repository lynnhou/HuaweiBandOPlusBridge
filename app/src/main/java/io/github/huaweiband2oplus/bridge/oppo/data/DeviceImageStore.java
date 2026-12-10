// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.data;

import android.content.Context;
import android.os.UserManager;
import io.github.huaweiband2oplus.bridge.oppo.integration.DeviceCardProvider;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/**
 * Provides the device picture shown inside OPPO Health / ColorOS Device Space.
 *
 * <p>The upstream bridge downloaded a Xiaomi band render from Mi Fitness, which is
 * both offline-unavailable and simply the wrong product. Huawei wearables need a
 * Huawei picture. Since 1.2.0 there are family-specific renders (Band 9 / 10 / 11,
 * WATCH GT, WATCH FIT, WATCH Ultimate). They are bundled in assets, copied to the
 * app's private files dir, then served through {@link DeviceCardProvider#openFile}.
 * Everything is offline and deterministic: no network, no Xiaomi database.</p>
 */
public final class DeviceImageStore {
    private static final String PREF = "device-image";
    /** Bumped in 1.2.0 so already-registered devices pick up the new family renders. */
    private static final String PICK = "huawei_builtin_v2";
    private static final String SOURCE = "builtin";

    private DeviceImageStore() {}

    /** Ensure the built-in Huawei picture is published for the current registration. */
    public static void requestRefresh(Context context) {
        final Context app = context.getApplicationContext() == null
                ? context : context.getApplicationContext();
        new Thread(() -> {
            try {
                if (refreshIfNeeded(app)) {
                    new BandStateRepository(app).noteDeviceImage();
                }
            } catch (RuntimeException failure) {
                SessionLog.line(app, "bridge DEVICE_IMAGE_UNAVAILABLE " + failure.getClass().getSimpleName());
            }
        }, "band-device-image").start();
    }

    /** Content URI of the current picture, or empty when this registration has none. */
    public static String uri(Context context) {
        try {
            LocalPrefs state = LocalPrefs.open(context, "band-state");
            if (!state.getBoolean("registered", false)) return "";
            LocalPrefs image = LocalPrefs.open(context, PREF);
            // Keep the same gating as refreshIfNeeded: a stale Xiaomi-era row must never
            // produce a URI that openFile() cannot resolve.
            if (!SOURCE.equals(image.getString("source", ""))) return "";
            if (!PICK.equals(image.getString("pick", ""))) return "";
            if (!state.getString("modelId", "").equals(image.getString("model", ""))) return "";
            File file = new File(image.getString("file", ""));
            if (!file.isFile() || file.length() == 0) return "";
            long version = image.getLong("version", 0);
            return "content://" + DeviceCardProvider.AUTHORITY
                    + "/device_image/miband-body-" + version + ".png";
        } catch (RuntimeException unavailable) {
            return "";
        }
    }

    /** The on-disk PNG backing {@link #uri(Context)}, or null. */
    public static File file(Context context) {
        if (uri(context).isEmpty()) return null;
        try {
            File stored = new File(LocalPrefs.open(context, PREF).getString("file", ""));
            return stored.isFile() ? stored : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /**
     * Copy the bundled render into private storage. Re-runs when the shape
     * (band vs watch) changes or the file went missing, but never hits the network.
     */
    static boolean refreshIfNeeded(Context context) {
        UserManager users = context.getSystemService(UserManager.class);
        if (users == null || !users.isUserUnlocked()) return false;
        LocalPrefs state = LocalPrefs.open(context, "band-state");
        if (!state.getBoolean("registered", false)) return false;
        String model = state.getString("modelId", "");
        String shape = watchShape(context, state) ? "watch" : "band";
        String display = state.getString("name", "");
        String asset = BandCatalog.deviceImage(display.isEmpty() ? model : display) + ".png";
        LocalPrefs image = LocalPrefs.open(context, PREF);
        File current = new File(image.getString("file", ""));
        boolean ready = SOURCE.equals(image.getString("source", ""))
                && PICK.equals(image.getString("pick", ""))
                && model.equals(image.getString("model", ""))
                && shape.equals(image.getString("shape", ""))
                && asset.equals(image.getString("asset", ""))
                && current.isFile() && current.length() > 0;
        if (ready) return false;

        File dir = new File(context.getFilesDir(), "device-image");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            SessionLog.line(context, "bridge DEVICE_IMAGE_UNAVAILABLE DEVICE_IMAGE_STORE");
            return false;
        }
        long version = image.getLong("version", 0) + 1;
        File next = new File(dir, "body-" + version + ".png");
        File temp = new File(dir, "body-" + version + ".tmp");
        try (InputStream in = context.getAssets().open(asset);
             OutputStream out = new FileOutputStream(temp)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
        } catch (Exception failure) {
            temp.delete();
            SessionLog.line(context, "bridge DEVICE_IMAGE_UNAVAILABLE " + failure.getClass().getSimpleName());
            return false;
        }
        if (!temp.renameTo(next)) {
            temp.delete();
            SessionLog.line(context, "bridge DEVICE_IMAGE_UNAVAILABLE DEVICE_IMAGE_STORE");
            return false;
        }
        String previous = image.getString("file", "");
        if (!image.edit().putString("model", model).putString("shape", shape)
                .putString("pick", PICK).putString("source", SOURCE)
                .putString("sku", "").putString("url", "").putString("asset", asset)
                .putString("file", next.getAbsolutePath())
                .putLong("fetchedAtMs", System.currentTimeMillis())
                .putLong("lastAttemptMs", System.currentTimeMillis())
                .putLong("version", version).commit()) {
            next.delete();
            return false;
        }
        if (!previous.isEmpty() && !previous.equals(next.getAbsolutePath())) new File(previous).delete();
        SessionLog.line(context, "bridge DEVICE_IMAGE source=" + SOURCE + " shape=" + shape
                + " version=" + version);
        return true;
    }

    /** True when the registered wearable is a round watch rather than a slim band. */
    private static boolean watchShape(Context context, LocalPrefs state) {
        String name = state.getString("name", "");
        String raw = name.isEmpty() ? state.getString("modelId", "") : name;
        return BandCatalog.watchForm(raw);
    }
}
