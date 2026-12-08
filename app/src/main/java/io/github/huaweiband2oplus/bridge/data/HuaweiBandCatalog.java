package io.github.huaweiband2oplus.bridge.data;

/**
 * Catalog of supported Huawei Band models.
 */
public final class HuaweiBandCatalog {
    private HuaweiBandCatalog() {}

    public static final String MODEL_BAND9 = "Huawei Band 9";
    public static final String MODEL_BAND8 = "Huawei Band 8";
    public static final String MODEL_BAND7 = "Huawei Band 7";

    /**
     * Get health category for a model ID. Huawei bands are always "Band".
     */
    public static String healthCategory(String modelId) {
        if (modelId == null) return "Band";
        String lower = modelId.toLowerCase();
        if (lower.contains("watch") || lower.contains("gt")) return "Watch";
        return "Band";
    }

    /**
     * Check if a device name matches a supported Huawei Band.
     */
    public static boolean isSupportedBand(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase();
        return lower.contains("huawei band 9") || lower.contains("huawei band 8")
                || lower.contains("huawei band 7") || lower.contains("huawei band");
    }
}
