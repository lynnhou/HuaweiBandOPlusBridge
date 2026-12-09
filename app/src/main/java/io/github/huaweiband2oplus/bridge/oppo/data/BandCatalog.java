// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.data;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Huawei wearable display names and OPPO device-card categories.
 *
 * <p>The naming/category rules follow the mature H2O bridge (a fork of
 * Miband-OPlusBridge): Huawei devices are registered with the OPPO Health
 * "Band" category, while ColorOS Device Space gets a WATCH card for watches
 * and a WRISTBAND card for bands. Recognising the model correctly is what
 * makes the health card, notification routing and tile behave like a watch.</p>
 */
public final class BandCatalog {
    private static final Pattern GT = Pattern.compile(
            "GT\\s?([0-9]+)\\s*(PRO|SE|RUNNER|CYBER)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern BAND = Pattern.compile(
            "BAND\\s?([0-9]+)\\s*(PRO|PLUS|NFC)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern FIT = Pattern.compile(
            "WATCH\\s?FIT\\s?([0-9]+)\\s*(PRO)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern WATCH = Pattern.compile(
            "WATCH\\s?([3-9])\\s*(PRO)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern ULTIMATE = Pattern.compile(
            "ULTIMATE\\s?([0-9])?", Pattern.CASE_INSENSITIVE);

    private BandCatalog() {}

    /** True for names advertised by Huawei/Honor bands and watches. */
    public static boolean looksLikeBand(String advertisedName) {
        if (advertisedName == null || advertisedName.isBlank()) return false;
        String n = advertisedName.toUpperCase(Locale.ROOT);
        boolean brand = n.contains("HUAWEI") || n.contains("HONOR")
                || n.startsWith("WATCH") || n.contains("GT") || n.contains("BAND")
                || n.contains("FIT") || n.contains("ULTIMATE");
        boolean wearable = n.contains("WATCH") || n.contains("BAND") || n.contains("GT")
                || n.contains("FIT") || n.contains("BRACELET") || n.contains("ULTIMATE");
        return brand && wearable;
    }

    /** Normalise a Bluetooth advertised name or stored model into a stable device name. */
    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String n = raw.trim().toUpperCase(Locale.ROOT)
                .replaceAll("[-_][0-9A-F]{3,4}$", "")
                .replace("GT 3", "GT3").replace("GT 2", "GT2").replace("GT 4", "GT4")
                .replace("GT 5", "GT5").replace("GT 6", "GT6").replace("GT 7", "GT7")
                .replaceAll("\\s+", " ").trim();
        Matcher ultimate = ULTIMATE.matcher(n);
        if (ultimate.find()) {
            return "HUAWEI WATCH Ultimate" + (ultimate.group(1) == null ? "" : " " + ultimate.group(1));
        }
        Matcher gt = GT.matcher(n);
        if (gt.find()) return "HUAWEI WATCH GT" + gt.group(1) + suffix(gt.group(2));
        Matcher fit = FIT.matcher(n);
        if (fit.find()) return "HUAWEI WATCH FIT " + fit.group(1) + suffix(fit.group(2));
        Matcher band = BAND.matcher(n);
        if (band.find()) return "HUAWEI Band " + band.group(1) + suffix(band.group(2));
        Matcher watch = WATCH.matcher(n);
        if (watch.find()) return "HUAWEI WATCH " + watch.group(1) + suffix(watch.group(2));
        String clean = sanitize(raw);
        return clean != null ? clean : "华为穿戴设备";
    }

    private static String suffix(String value) {
        return value == null || value.isBlank() ? "" : " " + value.toUpperCase(Locale.ROOT);
    }

    public static String displayName(String model, String rawName) {
        String fromRaw = normalize(rawName);
        if (!fromRaw.isEmpty() && !fromRaw.equals("华为穿戴设备")) return fromRaw;
        String fromModel = normalize(model);
        return fromModel.isEmpty() ? "华为穿戴设备" : fromModel;
    }

    /** OPPO Health record category. Verified H2O behaviour: Huawei wearables use Band. */
    public static String healthCategory(String model) {
        return "Band";
    }

    /** ColorOS Device Space card type. */
    public static String spaceType(String model) {
        return watchForm(model) ? "WATCH" : "WRISTBAND";
    }

    /** Drawable name used by Device Space. */
    public static String spaceIcon(String model) {
        return watchForm(model) ? "default_watch" : "default_wristband";
    }

    /** GT / WATCH / Ultimate use the watch tile and call routing; bands and FIT do not. */
    public static boolean watchForm(String model) {
        if (model == null || model.isBlank()) return false;
        String n = model.toUpperCase(Locale.ROOT).replace('-', ' ').replace('_', ' ');
        return GT.matcher(n).find() || WATCH.matcher(n).find() || ULTIMATE.matcher(n).find();
    }

    static String fromAdvertisedName(String raw) {
        String clean = normalize(raw);
        return clean.isEmpty() ? null : clean;
    }

    private static String sanitize(String value) {
        if (value == null) return null;
        String clean = value.replaceAll("[\\p{Cntrl}\\p{Cf}]", "").trim();
        if (clean.isEmpty() || clean.length() > 80) return null;
        return clean;
    }
}
