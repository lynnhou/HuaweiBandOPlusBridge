package io.github.lynnhou.bridge;

import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Weather hand-off from OPPO Health to the Huawei band, with an independent forecast fallback.
 *
 * <p>The LSPosed hook in {@code com.heytap.health} watches
 * {@code WeatherSnapshotProvider.URI}. Calling {@code requestRefresh} makes it fetch a fresh
 * snapshot from the Health app's own weather cloud and publish it back into our provider.
 * {@link #read(Context)} converts that snapshot into the Open-Meteo-shaped JSON expected by
 * bandcore's {@code WeatherSync}: WMO condition codes, Celsius, seconds for timestamps.</p>
 *
 * <p>On many ColorOS builds that snapshot contains <b>only current conditions</b> — the
 * daily / hourly arrays are empty, so the band's swipe-down "next days" page stays blank.
 * {@link OpenMeteoWeather} supplies a real 7-day + 24-hour forecast independently; this class
 * merges it in whenever the Health snapshot is short, and can even serve as the sole source
 * when the Health weather cloud is unavailable.</p>
 */
public final class HuaweiWeatherSource {
    private static final String TAG = "HuaweiOplusBridge";
    private static final String AUTHORITY = "io.github.lynnhou.bridge.oppo.weather";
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
        // Kick the independent forecast source too (non-blocking, TTL-guarded).
        try {
            OpenMeteoWeather.prefetch(context, OpenMeteoWeather.city(context));
        } catch (Throwable ignored) { }
    }

    /** Ask only the independent forecast source to refresh. */
    public static void refreshForecast(Context context) {
        try {
            OpenMeteoWeather.prefetch(context, OpenMeteoWeather.city(context));
        } catch (Throwable ignored) { }
    }

    /** Current snapshot in bandcore WeatherSync format, or null when there is nothing usable. */
    public static JSONObject read(Context context) {
        JSONObject health = null;
        String city = "";
        boolean healthAvailable = false;
        long healthAge = Long.MAX_VALUE;
        try {
            Bundle response = context.getApplicationContext().getContentResolver()
                    .call(android.net.Uri.parse(URI), "getSnapshot", null, null);
            if (response != null) {
                long updated = response.getLong("updatedAtMs", 0L);
                String json = response.getString("snapshot", "");
                healthAge = updated > 0 ? System.currentTimeMillis() - updated : Long.MAX_VALUE;
                healthAvailable = updated > 0 && healthAge <= MAX_AGE_MS && !json.isEmpty();
                if (healthAvailable) {
                    JSONObject raw = new JSONObject(json);
                    city = raw.optString("cityName", raw.optString("locationName", ""));
                    health = convert(raw);
                }
            }
        } catch (Throwable failure) {
            Log.w(TAG, "weather snapshot read failed: " + failure);
        }

        // The city from the Health snapshot is the best geocoding hint for the built-in source.
        try {
            OpenMeteoWeather.prefetch(context, city);
        } catch (Throwable ignored) { }
        JSONObject forecast = OpenMeteoWeather.read(context);
        long forecastAge = OpenMeteoWeather.updatedAt(context);

        // Diagnostic: log exactly which source is dead so the next export pinpoints the gap.
        io.github.lynnhou.bridge.SyncLog.append(context, "hwweather",
                "read | health=" + (healthAvailable ? "ok(" + (healthAge / 3600000) + "h ago)" : "dead(" + (healthAge == Long.MAX_VALUE ? "no snapshot" : (healthAge / 3600000) + "h stale") + ")")
                        + " forecast=" + (forecast != null ? "ok(" + (forecastAge > 0 ? (forecastAge / 3600000) + "h ago" : "fresh") + ")" : "null")
                        + " city=" + (city.isEmpty() ? "(empty)" : city));

        if (health == null) {
            // Health cloud unavailable / expired: the built-in forecast still gives the band
            // current conditions AND the next days, instead of leaving weather entirely blank.
            return forecast;
        }
        if (forecast == null) return health;
        return merge(health, forecast);
    }

    /** Prefer the Health current conditions; fill missing / short forecast arrays from Open-Meteo. */
    private static JSONObject merge(JSONObject health, JSONObject forecast) {
        try {
            JSONArray days = health.optJSONArray("daily");
            JSONArray hours = health.optJSONArray("hourly");
            JSONArray fDays = forecast.optJSONArray("daily");
            JSONArray fHours = forecast.optJSONArray("hourly");
            // The band's "next days" page is blank whenever a day has no timestamp or no
            // icon/temperature pair. OPPO's snapshot frequently has 1-2 short rows with
            // timeMs=0, so a plain length check is not enough: validate every entry and
            // replace the whole array with our 7-day source when anything is missing.
            if (fDays != null && !validDays(days)) health.put("daily", fDays);
            if (fHours != null && !validHours(hours)) health.put("hourly", fHours);

            JSONObject today = health.optJSONObject("today");
            JSONObject fToday = forecast.optJSONObject("today");
            if (today != null && fToday != null) {
                if (!today.has("max") && fToday.has("max")) today.put("max", fToday.get("max"));
                if (!today.has("min") && fToday.has("min")) today.put("min", fToday.get("min"));
            }
            JSONObject cur = health.optJSONObject("cur");
            JSONObject fCur = forecast.optJSONObject("cur");
            if (cur != null && fCur != null) {
                for (String key : new String[]{"temp", "code", "hum", "feel", "wind", "dir", "uv"}) {
                    if (!cur.has(key) && fCur.has(key)) cur.put(key, fCur.get(key));
                }
            }
            if (!health.has("loc") || health.optString("loc", "").isEmpty()) {
                health.put("loc", forecast.optString("loc", ""));
            }
        } catch (Throwable failure) {
            Log.w(TAG, "weather merge failed: " + failure);
        }
        return health;
    }

    private static boolean validDays(JSONArray days) {
        if (days == null || days.length() < 3) return false;
        for (int i = 0; i < days.length(); i++) {
            JSONObject d = days.optJSONObject(i);
            if (d == null || d.optLong("t", 0) <= 0 || d.optInt("code", -1) < 0
                    || !Double.isFinite(d.optDouble("max", Double.NaN))
                    || !Double.isFinite(d.optDouble("min", Double.NaN))) return false;
        }
        return true;
    }

    private static boolean validHours(JSONArray hours) {
        if (hours == null || hours.length() < 6) return false;
        for (int i = 0; i < hours.length(); i++) {
            JSONObject h = hours.optJSONObject(i);
            if (h == null || h.optLong("t", 0) <= 0 || h.optInt("code", -1) < 0
                    || !Double.isFinite(h.optDouble("temp", Double.NaN))) return false;
        }
        return true;
    }

    /** True when OPPO Health's own weather snapshot is fresh (the band can show weather
     * even when the independent Open-Meteo cache is still empty). Cheap: one provider call. */
    public static boolean snapshotFresh(Context context) {
        try {
            Bundle response = context.getApplicationContext().getContentResolver()
                    .call(android.net.Uri.parse(URI), "getSnapshot", null, null);
            if (response == null) return false;
            long updated = response.getLong("updatedAtMs", 0L);
            return updated > 0 && System.currentTimeMillis() - updated <= MAX_AGE_MS;
        } catch (Throwable failure) {
            return false;
        }
    }

    /** Short status string for the weather diagnostic row. */
    public static String describe(Context context) {
        JSONObject w = OpenMeteoWeather.read(context);
        long updated = OpenMeteoWeather.updatedAt(context);
        if (w == null || updated <= 0) return "独立预报尚未获取";
        int days = w.optJSONArray("daily") == null ? 0 : w.optJSONArray("daily").length();
        int hours = w.optJSONArray("hourly") == null ? 0 : w.optJSONArray("hourly").length();
        long minutes = Math.max(0, (System.currentTimeMillis() - updated) / 60_000L);
        return days + " 天 · " + hours + " 小时 · " + minutes + " 分钟前更新"
                + (OpenMeteoWeather.city(context).isEmpty() ? " · IP 定位" : " · " + OpenMeteoWeather.city(context));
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
