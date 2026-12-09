// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.data;

import java.util.Locale;

/**
 * Device-family rules distilled from the H2O bridge's DeviceProfile.
 *
 * <p>Family decides the pairing path and transport hints shown to the user:
 * GT classic watches, HarmonyOS watches, bands/FIT and generic wearables.
 * The BLE session in this app handles band-class devices; GT/watch-class
 * devices normally expose classic Bluetooth (RFCOMM) and need the system
 * Bluetooth pairing step first.</p>
 */
public final class HuaweiDeviceFamilies {
    public enum Family {
        GT_CLASSIC("WATCH GT 系列（GT2/GT3/GT4/GT5/GT6）", "BR/EDR + RFCOMM",
                new String[]{"授权 Root", "系统蓝牙配对", "桥接配对认证"}),
        WATCH_HARMONY("WATCH 3/4/5/6、Ultimate", "BR/EDR + RFCOMM",
                new String[]{"授权 Root", "系统蓝牙配对", "桥接配对认证"}),
        BAND_LITE("Band / WATCH FIT 系列", "BLE + HiChain",
                new String[]{"脱离华为运动健康", "开始连接并在手环上确认"}),
        GENERIC("通用华为穿戴", "自动探测",
                new String[]{"授权 Root", "系统蓝牙配对", "开始连接"});

        public final String label;
        public final String transport;
        public final String[] steps;

        Family(String label, String transport, String[] steps) {
            this.label = label;
            this.transport = transport;
            this.steps = steps;
        }
    }

    private HuaweiDeviceFamilies() {}

    public static Family classify(String model) {
        if (model == null || model.isBlank()) return Family.GENERIC;
        // Codename / hardware codes (e.g. "Kimi-B29FB") carry no readable token,
        // so resolve to the Chinese retail name first, then classify that.
        String friendly = BandCatalog.normalize(model);
        String m = (friendly + " " + model).toUpperCase(Locale.ROOT)
                .replace('-', ' ').replace('_', ' ').replaceAll("\\s+", " ").trim();
        if (m.contains("手环") || m.contains("BAND") || m.contains("WATCH FIT")
                || m.contains("HUAWEI FIT") || m.contains("FIT")) {
            return Family.BAND_LITE;
        }
        if (m.contains("GT")) return Family.GT_CLASSIC;
        if (m.contains("ULTIMATE") || m.matches(".*WATCH\\s*[3-9].*")
                || m.matches(".*WATCH[3-9].*") || m.contains("HONOR") || m.contains("MAGIC")
                || m.contains("华为 WATCH")) {
            return Family.WATCH_HARMONY;
        }
        return Family.GENERIC;
    }

    public static String describe(String model) {
        Family family = classify(model);
        return family.label + " · " + family.transport;
    }
}
