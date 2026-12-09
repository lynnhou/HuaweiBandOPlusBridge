package io.github.huaweiband2oplus.bridge;

import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Weather hand-off from OPPO Health to the Huawei band.
 *
 * <p>The LSPosed hook in {@code com.heytap.health} watches
 * {@code WeatherSnapshotProvider.URI}. Calling {@code requestRefresh} makes it fetch a fresh
 * snapshot from the Health app's own weather cloud and publish it back into our provider.
 * {@link #read(Context)} converts that snapshot into the Open-Meteo-shaped JSON expected by
 * bandcore's {@code WeatherSync}: WMO condition codes, Celsius, seconds for timestamps.</p>
 */
public final class HuaweiWeatherSource {
    private static final String TAG = "HuaweiOplusBridge";
    private static final String AUTHORITY = "io.github.huaweiband2oplus.bridge.oppo.weather";
    private static final String URI = "content://" + AUTHORITY + "/request";
    private static final long MAX_AGE_MS = 6L * 3_600_000L;

    private HuaweiWeatherSource() {}

    /** Ask the OPPO Health hook for a fresh snapshot. Safe to call repeatedly. */
    public static void requestRefresh(Context context) {
        try {
            Bundle response = context.getApplicationContext().getContentResolver()
                    .call(android.net.Uri.parse(URI), "requestRefresh", null, null);
            String status = response == null ? "NO_PROVIDER" : response.getString("status", "");
            Log.i(TAG, "weather refresh request -> " + status);
        } catch (Throwable failure) {
            Log.w(TAG, "weather refresh request failed: " + failure);
        }
    }

    /** Current snapshot in bandcore WeatherSync format, or null when there is nothing usable. */
    public static JSONObject read(Context context) {
        try {
            Bundle response = context.getApplicationContext().getContentResolver()
                    .call(android.net.Uri.parse(URI), "getSnapshot", null, null);
            if (response == null) return null;
            long updated = response.getLong("updatedAtMs", 0L);
            if (updated <= 0 || System.currentTimeMillis() - updated > MAX_AGE_MS) return null;
            String json = response.getString("snapshot", "");
            if (json.isEmpty()) return null;
            return convert(new JSONObject(json));
        } catch (Throwable failure) {
            Log.w(TAG, "weather snapshot read failed: " + failure);
            return null;
        }
    }

    private static JSONObject convert(JSONObject s) throws Exception {
        boolean fahrenheit = "f".equals(s.optString("unit", "c"));
        JSONArray dailyIn = s.optJSONArray("daily");
        JSONArray hourlyIn = s.optJSONArray("hourly");

        JSONObject cur = new JSONObject();
        double temp = s.optDouble("temperature", Double.NaN);
        if (Double.isFinite(temp)) cur.put("temp", celsius(temp, fahrenheit));
        int code = s.optInt("conditionCode", -1);
        if (code >= 0) cur.put("code", wmo(code));
        if (s.has("humidity")) cur.put("hum", s.optInt("humidity"));
        if (s.has("feelsLike")) cur.put("feel", celsius(s.optDouble("feelsLike"), fahrenheit));
        if (s.has("windPower")) cur.put("wind", s.optDouble("windPower"));
        if (s.has("windDegree")) cur.put("dir", s.optInt("windDegree"));
        if (s.has("uvIndex")) cur.put("uv", s.optInt("uvIndex"));

        JSONObject today = new JSONObject();
        if (dailyIn != null && dailyIn.length() > 0) {
            JSONObject d = dailyIn.getJSONObject(0);
            if (d.has("maxTemp")) today.put("max", celsius(d.optDouble("maxTemp"), fahrenheit));
            if (d.has("minTemp")) today.put("min", celsius(d.optDouble("minTemp"), fahrenheit));
        }

        JSONArray hourly = new JSONArray();
        if (hourlyIn != null) {
            for (int i = 0; i < hourlyIn.length() && i < 24; i++) {
                JSONObject h = hourlyIn.getJSONObject(i);
                JSONObject item = new JSONObject();
                item.put("t", h.optLong("timeMs", 0L) / 1000L);
                item.put("temp", celsius(h.optDouble("temperature"), fahrenheit));
                item.put("code", wmo(h.optInt("conditionCode", -1)));
                hourly.put(item);
            }
        }

        JSONArray daily = new JSONArray();
        if (dailyIn != null) {
            for (int i = 0; i < dailyIn.length() && i < 8; i++) {
                JSONObject d = dailyIn.getJSONObject(i);
                JSONObject item = new JSONObject();
                item.put("t", d.optLong("timeMs", 0L) / 1000L);
                item.put("max", celsius(d.optDouble("maxTemp"), fahrenheit));
                item.put("min", celsius(d.optDouble("minTemp"), fahrenheit));
                item.put("code", wmo(d.optInt("dayCode", d.optInt("conditionCode", -1))));
                daily.put(item);
            }
        }

        JSONObject out = new JSONObject();
        out.put("loc", s.optString("cityName", s.optString("locationName", "")));
        out.put("t", s.optLong("publishedAtMs", System.currentTimeMillis()) / 1000L);
        out.put("cur", cur);
        out.put("today", today);
        out.put("hourly", hourly);
        out.put("daily", daily);
        return out;
    }

    private static double celsius(double value, boolean fahrenheit) {
        if (!Double.isFinite(value)) return 0;
        return fahrenheit ? (value - 32.0) * 5.0 / 9.0 : value;
    }

    /**
     * OHealth WeatherCodeNewEnum (1..71) -> WMO weather interpretation code.
     * The mapping is intentionally coarse: it preserves the icon family (clear / cloudy /
     * rain / snow / storm) rather than guessing Huawei's exact per-code table.
     */
    static int wmo(int code) {
        if (code == 1 || code == 6 || code == 7 || code == 54 || code == 55 || code == 68) return 0;
        if ((code >= 2 && code <= 5) || code == 56 || code == 57 || code == 58 || code == 59 || code == 69) return 2;
        if (code == 8 || (code >= 18 && code <= 20)) return 3;
        if ((code >= 9 && code <= 13) || code == 48 || code == 49) return 61;
        if ((code >= 14 && code <= 17) || (code >= 38 && code <= 40)) return 63;
        if ((code >= 22 && code <= 25) || (code >= 27 && code <= 30)) return 71;
        if (code >= 31 && code <= 37) return 73;
        if ((code >= 41 && code <= 47) || (code >= 50 && code <= 53) || (code >= 60 && code <= 67)) return 95;
        return 2;
    }
}
