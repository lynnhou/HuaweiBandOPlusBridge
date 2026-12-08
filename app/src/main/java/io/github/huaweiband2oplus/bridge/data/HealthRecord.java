package io.github.huaweiband2oplus.bridge.data;

import org.json.JSONObject;

/**
 * Health record from Huawei Band, stored locally and later imported to OPPO Health.
 */
public class HealthRecord {
    public String recordId;
    public String deviceId;
    public String kind;       // "steps_day", "steps_interval", "heart_rate", "sleep", "spo2"
    public long startMs;
    public long endMs;
    public Long value;        // steps count or heart rate bpm
    public Long calories;
    public Double distance;
    public String timezone;
    public int revision;
    public String measurementMode; // "continuous", "resting", "walking", "sleep"

    public HealthRecord() {}

    public HealthRecord(String recordId, String deviceId, String kind,
                        long startMs, long endMs, Long value,
                        Long calories, Double distance, String timezone,
                        int revision, String measurementMode) {
        this.recordId = recordId;
        this.deviceId = deviceId;
        this.kind = kind;
        this.startMs = startMs;
        this.endMs = endMs;
        this.value = value;
        this.calories = calories;
        this.distance = distance;
        this.timezone = timezone;
        this.revision = revision;
        this.measurementMode = measurementMode;
    }

    public JSONObject toJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("recordId", recordId);
            obj.put("deviceId", deviceId);
            obj.put("kind", kind);
            obj.put("startMs", startMs);
            obj.put("endMs", endMs);
            obj.put("value", value);
            obj.put("calories", calories);
            obj.put("distance", distance);
            obj.put("timezone", timezone);
            obj.put("revision", revision);
            obj.put("measurementMode", measurementMode);
        } catch (Exception e) {
            // ignore
        }
        return obj;
    }

    public static HealthRecord fromJson(JSONObject obj) {
        if (obj == null) return null;
        HealthRecord r = new HealthRecord();
        try {
            r.recordId = obj.optString("recordId");
            r.deviceId = obj.optString("deviceId");
            r.kind = obj.optString("kind");
            r.startMs = obj.optLong("startMs");
            r.endMs = obj.optLong("endMs");
            r.value = obj.has("value") && !obj.isNull("value") ? obj.getLong("value") : null;
            r.calories = obj.has("calories") && !obj.isNull("calories") ? obj.getLong("calories") : null;
            r.distance = obj.has("distance") && !obj.isNull("distance") ? obj.getDouble("distance") : null;
            r.timezone = obj.optString("timezone");
            r.revision = obj.optInt("revision");
            r.measurementMode = obj.optString("measurementMode");
        } catch (Exception e) {
            return null;
        }
        return r;
    }
}
