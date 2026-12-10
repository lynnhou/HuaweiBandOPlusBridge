// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.data;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Huawei wearable display names and OPPO device-card categories.
 *
 * <p>Huawei wearables do not advertise a friendly name over BLE: Band 9 reports
 * its internal codename (e.g. {@code Kimi-B29FB}), GT/WATCH models report a
 * hardware code such as {@code MIL-B19}. Showing that raw code in OPPO Health
 * is useless to a person, so this catalog maps codenames/model codes to the
 * Chinese retail names, following the model-table approach used by the mature
 * H2O bridge. The OPPO Health record category stays {@code Band} (verified by
 * H2O), and ColorOS Device Space gets a WATCH card for watches / WRISTBAND for
 * bands.</p>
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

    /**
     * Huawei internal codenames / model codes to Chinese retail names.
     * A code is matched by its leading token before the {@code -XXXX} suffix,
     * compared case-insensitively. Keys are lowercase.
     */
    private static final String[][] CODENAMES = {
            // --- Band series (official model codes, per Huawei support tables) ---
            // Band 6 FRA-B19/B29 · Band 7 LEA-B19/B29 · Band 8 ASK-B19/B29
            // Band 9 KIM-B19/B29 · Band 10 NOR-B19/B29/B39 · Band 11 CDY-B19/B29/B39, 11 Pro CDY-B59
            {"cdy", "华为手环 11"}, {"cdy-b19", "华为手环 11"}, {"cdy-b29", "华为手环 11"},
            {"cdy-b39", "华为手环 11"}, {"cdy-b59", "华为手环 11 Pro"},
            {"nora", "华为手环 10"}, {"nor", "华为手环 10"},
            {"nor-b19", "华为手环 10"}, {"nor-b29", "华为手环 10"}, {"nor-b39", "华为手环 10"},
            {"kimi", "华为手环 9"}, {"kim", "华为手环 9"},
            {"kim-b19", "华为手环 9"}, {"kim-b29", "华为手环 9"},
            {"ask", "华为手环 8"}, {"ask-b19", "华为手环 8"}, {"ask-b29", "华为手环 8"},
            {"band-b19", "华为手环 8"}, {"band8", "华为手环 8"},
            {"leah", "华为手环 8"}, {"leah-b19", "华为手环 8"},
            {"lea", "华为手环 7"}, {"lea-b19", "华为手环 7"}, {"lea-b29", "华为手环 7"},
            {"frida", "华为手环 7"}, {"frida-b19", "华为手环 7"},
            {"fra", "华为手环 6"}, {"fra-b19", "华为手环 6"}, {"fra-b29", "华为手环 6"},
            {"tony", "华为手环 6"}, {"tony-b19", "华为手环 6"},
            {"stefan", "华为手环 6"}, {"stefan-b19", "华为手环 6"},
            {"argo", "华为手环 6"}, {"argo-b19", "华为手环 6"},
            {"hector", "华为手环 4"}, {"hector-b19", "华为手环 4"},
            {"terry", "华为手环 3"}, {"terry-b19", "华为手环 3"},
            // --- WATCH FIT ---
            {"tia", "华为 WATCH FIT"}, {"tia-b09", "华为 WATCH FIT"},
            {"tia-b19", "华为 WATCH FIT"},
            {"sya", "华为 WATCH FIT 2"}, {"sya-b09", "华为 WATCH FIT 2"},
            {"sya-b19", "华为 WATCH FIT 2"}, {"yoda-b09", "华为 WATCH FIT 2"},
            {"mela", "华为 WATCH FIT 3"}, {"mela-b19", "华为 WATCH FIT 3"},
            {"fit3", "华为 WATCH FIT 3"},
            // --- WATCH GT classic ---
            {"mil", "华为 WATCH GT 3"}, {"mil-b19", "华为 WATCH GT 3"},
            {"jupiter", "华为 WATCH GT 3 Pro"}, {"jpt-b19", "华为 WATCH GT 3 Pro"},
            {"jpt-b29", "华为 WATCH GT 3 Pro"},
            {"latona", "华为 WATCH GT 2"}, {"ltn-b19", "华为 WATCH GT 2"},
            {"vidar", "华为 WATCH GT 2 Pro"}, {"vid-b19", "华为 WATCH GT 2 Pro"},
            {"ararat", "华为 WATCH GT 4"}, {"ara-b19", "华为 WATCH GT 4"},
            {"ara-b29", "华为 WATCH GT 4"},
            {"pnx", "华为 WATCH GT 4"}, {"pnx-b19", "华为 WATCH GT 4"},
            {"vli", "华为 WATCH GT 5"}, {"vli-b19", "华为 WATCH GT 5"},
            {"vli-b29", "华为 WATCH GT 5"},
            {"rav", "华为 WATCH GT 5 Pro"}, {"rav-b19", "华为 WATCH GT 5 Pro"},
            // --- HarmonyOS WATCH / Ultimate ---
            {"galileo", "华为 WATCH 3"}, {"gll-al00", "华为 WATCH 3"},
            {"gll", "华为 WATCH 3"},
            {"arch", "华为 WATCH 4"}, {"arc-al00", "华为 WATCH 4"},
            {"arc", "华为 WATCH 4"},
            {"clb", "华为 WATCH Ultimate"}, {"clb-b19", "华为 WATCH Ultimate"},
            {"columbus", "华为 WATCH Ultimate"},
            {"mars", "华为 WATCH Ultimate"},
            {"huawei-watch", "华为 WATCH"},
    };

    private BandCatalog() {}

    /** True for names advertised by Huawei/Honor bands and watches, including codenames. */
    public static boolean looksLikeBand(String advertisedName) {
        if (advertisedName == null || advertisedName.isBlank()) return false;
        String n = advertisedName.toUpperCase(Locale.ROOT);
        boolean brand = n.contains("HUAWEI") || n.contains("HONOR")
                || n.startsWith("WATCH") || n.contains("GT") || n.contains("BAND")
                || n.contains("FIT") || n.contains("ULTIMATE") || codename(n) != null;
        boolean wearable = n.contains("WATCH") || n.contains("BAND") || n.contains("GT")
                || n.contains("FIT") || n.contains("BRACELET") || n.contains("ULTIMATE")
                || codename(n) != null;
        return brand && wearable;
    }

    /** Normalise a Bluetooth name / model code into a stable Chinese retail name. */
    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String clean = raw.trim();
        // Codename first: "Kimi-B29FB", "MIL-B19", "huawei.watch.gt3", ...
        String code = codename(clean);
        if (code != null) return code;
        String n = clean.toUpperCase(Locale.ROOT)
                .replaceAll("[-_][0-9A-F]{3,6}$", "")
                .replace("GT 3", "GT3").replace("GT 2", "GT2").replace("GT 4", "GT4")
                .replace("GT 5", "GT5").replace("GT 6", "GT6").replace("GT 7", "GT7")
                .replaceAll("\\s+", " ").trim();
        Matcher ultimate = ULTIMATE.matcher(n);
        if (ultimate.find()) {
            return "华为 WATCH Ultimate" + (ultimate.group(1) == null ? "" : " " + ultimate.group(1));
        }
        Matcher gt = GT.matcher(n);
        if (gt.find()) return "华为 WATCH GT " + gt.group(1) + suffix(gt.group(2));
        Matcher fit = FIT.matcher(n);
        if (fit.find()) return "华为 WATCH FIT " + fit.group(1) + suffix(fit.group(2));
        Matcher band = BAND.matcher(n);
        if (band.find()) return "华为手环 " + band.group(1) + suffix(band.group(2));
        Matcher watch = WATCH.matcher(n);
        if (watch.find()) return "华为 WATCH " + watch.group(1) + suffix(watch.group(2));
        // A bare codename-like token (e.g. "Kimi-B29FB") must never leak into the UI.
        if (looksLikeOpaqueCode(clean)) return "华为穿戴设备";
        String readable = sanitize(raw);
        return readable != null ? readable : "华为穿戴设备";
    }

    /**
     * Human-readable name shown in OPPO Health and in the app.
     * Handles both a fresh raw BLE name and a previously stored code name.
     */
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

    /** Bundled device render for OPPO Health: Band 9 / 10 / 11, or the watch render. */
    public static String deviceImage(String model) {
        if (watchForm(model)) return "huawei_watch";
        String n = normalize(model);
        if (n.contains("11")) return "huawei_band11";
        if (n.contains("10")) return "huawei_band10";
        return "huawei_band9";
    }

    /** GT / WATCH / Ultimate use the watch tile and call routing; bands and FIT do not. */
    public static boolean watchForm(String model) {
        if (model == null || model.isBlank()) return false;
        String n = model.toUpperCase(Locale.ROOT).replace('-', ' ').replace('_', ' ');
        return GT.matcher(n).find() || WATCH.matcher(n).find() || ULTIMATE.matcher(n).find()
                || n.contains("MIL") || n.contains("JPT") || n.contains("ARA")
                || n.contains("VLI") || n.contains("GLL") || n.contains("ARC")
                || n.contains("CLB") || n.contains("MARS");
    }

    static String fromAdvertisedName(String raw) {
        String clean = normalize(raw);
        return clean.isEmpty() ? null : clean;
    }

    /** Lookup a Huawei codename / model code. Returns the Chinese name or null. */
    private static String codename(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        // Strip a trailing "-XXXX" / "_XXXX" radio suffix, and any dotted model id tail.
        String head = lower.replaceAll("[-_][0-9a-z]{2,6}$", "");
        if (lower.startsWith("cdy-b59")) return "华为手环 11 Pro";
        for (String[] row : CODENAMES) {
            if (lower.equals(row[0]) || head.equals(row[0])
                    || lower.startsWith(row[0] + "-") || lower.startsWith(row[0] + "_")) {
                return row[1];
            }
        }
        // Dotted ids from the reference model table, e.g. "huawei.watch.gt3".
        if (lower.startsWith("huawei.watch.gt")) {
            String digits = lower.replaceAll("[^0-9]", "");
            return digits.isEmpty() ? "华为 WATCH GT" : "华为 WATCH GT " + digits;
        }
        return null;
    }

    /** True for opaque hardware codes that should never be shown as a device name. */
    private static boolean looksLikeOpaqueCode(String value) {
        String v = value.trim();
        if (v.length() < 3 || v.length() > 40) return false;
        if (!v.matches("[A-Za-z0-9._\\-]+")) return false;
        // "Kimi-B29FB", "MIL-B19", "OB19B1" — letter/digit code, no readable word.
        return v.matches(".*\\d.*") && !v.contains(" ") && !v.contains("HUAWEI")
                && !v.contains("WATCH") && !v.contains("BAND") && !v.contains("GT")
                && !v.contains("FIT") && !v.contains("ULTIMATE");
    }

    private static String suffix(String value) {
        return value == null || value.isBlank() ? "" : " " + value.toUpperCase(Locale.ROOT);
    }

    private static String sanitize(String value) {
        if (value == null) return null;
        String clean = value.replaceAll("[\\p{Cntrl}\\p{Cf}]", "").trim();
        if (clean.isEmpty() || clean.length() > 80) return null;
        return clean;
    }
}
