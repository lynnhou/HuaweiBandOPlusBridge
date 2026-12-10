package io.github.huaweiband2oplus.bridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * App-owned multi-day weather source (Open-Meteo, no API key, no location permission).
 *
 * <p>OPPO Health's weather snapshot often carries only current conditions on newer ColorOS
 * builds: {@code getDfw()} / {@code getHfw()} return empty lists, so the band's swipe-down
 * "next days" page stays blank even though the current weather is correct. This source fills
 * that gap independently: geocode the city name from the Health snapshot, then fetch a 7-day
 * daily forecast and 24-hour hourly forecast.</p>
 *
 * <p>Results are cached in SharedPreferences for {@link #TTL_MS}. All network work happens on a
 * single background thread; {@link #read(Context)} is non-blocking and safe to call from the
 * BLE sync loop. A failure leaves the previous cache intact (or returns null), so the Health
 * snapshot path is never broken by a network outage.</p>
 */
public final class OpenMeteoWeather {
    private static final String TAG = "HuaweiOplusBridge";
    private static final String PREF = "o2o_openmeteo";
    private static final long TTL_MS = 6L * 3_600_000L;
    private static final int TIMEOUT_MS = 8_000;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);
    private static volatile Runnable onUpdated;

    private OpenMeteoWeather() {}

    /** Called (on the main thread) whenever a fresh forecast was stored. */
    public static void setOnUpdated(Runnable callback) { onUpdated = callback; }

    /** Kick off a background refresh. Repeated calls inside the TTL are ignored. */
    public static void prefetch(Context context, String city) {
        Context app = context.getApplicationContext();
        SharedPreferences p = app.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        long updated = p.getLong("updatedAtMs", 0L);
        String lastCity = p.getString("city", "");
        boolean cityChanged = city != null && !city.isEmpty() && !city.equals(lastCity);
        if (!cityChanged && System.currentTimeMillis() - updated < TTL_MS
                && p.getString("payload", "").length() > 2) return;
        if (!IN_FLIGHT.compareAndSet(false, true)) return;
        final String wanted = city == null ? "" : city;
        IO.execute(() -> {
            try {
                fetch(app, wanted);
            } catch (Throwable failure) {
                Log.w(TAG, "open-meteo refresh failed: " + failure);
            } finally {
                IN_FLIGHT.set(false);
            }
        });
    }

    /**
     * Cached forecast in the exact shape bandcore's {@code WeatherSync} consumes, or null.
     * Shape: {@code {loc,t,cur:{temp,code,hum,feel,wind,dir},today:{max,min},hourly:[{t,temp,code,pop}],daily:[{t,max,min,code}]}}
     */
    public static JSONObject read(Context context) {
        String json = context.getApplicationContext()
                .getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("payload", "");
        if (json.length() < 2) return null;
        try {
            return new JSONObject(json);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static long updatedAt(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREF, Context.MODE_PRIVATE).getLong("updatedAtMs", 0L);
    }

    public static String city(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("city", "");
    }

    private static void fetch(Context app, String city) throws Exception {
        SharedPreferences p = app.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        double lat = Double.parseDouble(p.getString("lat", "NaN"));
        double lon = Double.parseDouble(p.getString("lon", "NaN"));
        if (!Double.isFinite(lat) || !Double.isFinite(lon) || !city.isEmpty()
                && !city.equals(p.getString("city", ""))) {
            double[] geo = geocode(city);
            if (geo == null && (!Double.isFinite(lat) || !Double.isFinite(lon))) {
                // OPPO's weather snapshot is often unavailable, leaving us with no city name.
                // A keyless IP geolocation is enough for a 0.1-degree forecast; it never
                // uploads band data and is only used once until a city is known.
                String[] byIp = geocodeByIp();
                if (byIp != null) {
                    geo = new double[]{Double.parseDouble(byIp[0]), Double.parseDouble(byIp[1])};
                    if (city.isEmpty()) city = byIp[2] == null ? "" : byIp[2];
                }
            }
            if (geo == null) {
                // Keep the last known coordinates: a geocoding failure must not discard a
                // perfectly good cached forecast.
                if (!Double.isFinite(lat) || !Double.isFinite(lon)) return;
            } else {
                lat = geo[0]; lon = geo[1];
                p.edit().putString("lat", Double.toString(lat))
                        .putString("lon", Double.toString(lon)).apply();
            }
        }

        // Huawei firmwares only render the multi-day page when the forecast packet carries
        // exactly 24 hourly rows and 8 daily rows (GB WeatherPackets.MAX_HOURS/MAX_DAYS,
        // Gadgetbridge issue 6973). Do NOT cap the API with forecast_hours: that returns just
        // the first 24 hours of the day, and after skipping past ones we would end up with
        // fewer than 24 rows, which makes the band discard the whole forecast. Ask for the
        // full 8 days of hourly data and take the next 24 hours from "now".
        String url = "https://api.open-meteo.com/v1/forecast?latitude=" + lat + "&longitude=" + lon
                + "&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,"
                + "wind_speed_10m,wind_direction_10m"
                + "&hourly=temperature_2m,weather_code,precipitation_probability"
                + "&daily=weather_code,temperature_2m_max,temperature_2m_min,sunrise,sunset"
                + "&timezone=auto&forecast_days=8";
        JSONObject raw = new JSONObject(get(url));
        JSONObject payload = convert(raw, city);
        if (payload == null) return;
        p.edit().putString("payload", payload.toString())
                .putLong("updatedAtMs", System.currentTimeMillis())
                .putString("city", city).apply();
        Runnable callback = onUpdated;
        if (callback != null) new Handler(Looper.getMainLooper()).post(callback);
    }

    private static double[] geocode(String city) {
        if (city == null || city.isEmpty()) return null;
        try {
            String url = "https://geocoding-api.open-meteo.com/v1/search?name="
                    + URLEncoder.encode(city, "UTF-8") + "&count=1&language=zh&format=json";
            JSONArray results = new JSONObject(get(url)).optJSONArray("results");
            if (results == null || results.length() == 0) return null;
            JSONObject first = results.getJSONObject(0);
            return new double[]{first.optDouble("latitude", Double.NaN),
                    first.optDouble("longitude", Double.NaN)};
        } catch (Throwable failure) {
            Log.w(TAG, "geocode failed: " + failure);
            return null;
        }
    }

    /** Coarse, keyless location fallback: {lat, lon, city}. */
    private static String[] geocodeByIp() {
        try {
            JSONObject j = new JSONObject(get("https://ipapi.co/json/"));
            String lat = j.optString("latitude", "");
            String lon = j.optString("longitude", "");
            if (lat.isEmpty() || lon.isEmpty()) return null;
            if (!Double.isFinite(Double.parseDouble(lat)) || !Double.isFinite(Double.parseDouble(lon)))
                return null;
            return new String[]{lat, lon, j.optString("city", "")};
        } catch (Throwable failure) {
            Log.w(TAG, "ip geolocation failed: " + failure);
            return null;
        }
    }

    private static JSONObject convert(JSONObject raw, String city) {
        try {
            JSONObject curIn = raw.optJSONObject("current");
            JSONObject dailyIn = raw.optJSONObject("daily");
            JSONObject hourlyIn = raw.optJSONObject("hourly");
            if (curIn == null || dailyIn == null || hourlyIn == null) return null;
            ZoneId zone = ZoneId.systemDefault();

            JSONObject cur = new JSONObject();
            cur.put("temp", round(curIn.optDouble("temperature_2m", 0)));
            cur.put("code", curIn.optInt("weather_code", 2));
            cur.put("hum", curIn.optInt("relative_humidity_2m", 0));
            cur.put("feel", round(curIn.optDouble("apparent_temperature", 0)));
            cur.put("wind", round(curIn.optDouble("wind_speed_10m", 0)));
            cur.put("dir", curIn.optInt("wind_direction_10m", 0));

            JSONArray dTime = dailyIn.optJSONArray("time");
            JSONArray dCode = dailyIn.optJSONArray("weather_code");
            JSONArray dMax = dailyIn.optJSONArray("temperature_2m_max");
            JSONArray dMin = dailyIn.optJSONArray("temperature_2m_min");
            JSONArray dRise = dailyIn.optJSONArray("sunrise");
            JSONArray dSet = dailyIn.optJSONArray("sunset");
            JSONArray daily = new JSONArray();
            if (dTime != null) {
                // 8 days (today + 7) is what the band needs; WeatherSync pads to exactly 8.
                for (int i = 0; i < dTime.length() && i < 8; i++) {
                    long t = LocalDate.parse(dTime.getString(i)).atStartOfDay(zone).toEpochSecond();
                    JSONObject d = new JSONObject();
                    d.put("t", t);
                    d.put("max", round(dMax == null ? 0 : dMax.optDouble(i, 0)));
                    d.put("min", round(dMin == null ? 0 : dMin.optDouble(i, 0)));
                    d.put("code", dCode == null ? 2 : dCode.optInt(i, 2));
                    if (dRise != null && !dRise.isNull(i)) {
                        try { d.put("rise", LocalDateTime.parse(dRise.getString(i)).atZone(zone).toEpochSecond()); }
                        catch (Throwable ignored) { }
                    }
                    if (dSet != null && !dSet.isNull(i)) {
                        try { d.put("set", LocalDateTime.parse(dSet.getString(i)).atZone(zone).toEpochSecond()); }
                        catch (Throwable ignored) { }
                    }
                    daily.put(d);
                }
            }

            JSONArray hTime = hourlyIn.optJSONArray("time");
            JSONArray hTemp = hourlyIn.optJSONArray("temperature_2m");
            JSONArray hCode = hourlyIn.optJSONArray("weather_code");
            JSONArray hPop = hourlyIn.optJSONArray("precipitation_probability");
            JSONArray hourly = new JSONArray();
            if (hTime != null) {
                long now = System.currentTimeMillis() / 1000L;
                for (int i = 0; i < hTime.length() && hourly.length() < 24; i++) {
                    long t = LocalDateTime.parse(hTime.getString(i)).atZone(zone).toEpochSecond();
                    if (t < now - 3_600L) continue;   // start from the current hour
                    JSONObject h = new JSONObject();
                    h.put("t", t);
                    h.put("temp", round(hTemp == null ? 0 : hTemp.optDouble(i, 0)));
                    h.put("code", hCode == null ? 2 : hCode.optInt(i, 2));
                    if (hPop != null) h.put("pop", hPop.optInt(i, 0));
                    hourly.put(h);
                }
            }
            if (daily.length() == 0) return null;

            JSONObject today = new JSONObject();
            if (daily.length() > 0) {
                JSONObject d0 = daily.getJSONObject(0);
                today.put("max", d0.opt("max"));
                today.put("min", d0.opt("min"));
            }
            JSONObject out = new JSONObject();
            out.put("loc", city);
            out.put("t", System.currentTimeMillis() / 1000L);
            out.put("cur", cur);
            out.put("today", today);
            out.put("hourly", hourly);
            out.put("daily", daily);
            return out;
        } catch (Throwable failure) {
            Log.w(TAG, "forecast convert failed: " + failure);
            return null;
        }
    }

    private static int round(double value) {
        return Double.isFinite(value) ? (int) Math.round(value) : 0;
    }

    private static String get(String url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept", "application/json");
            connection.setUseCaches(false);
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) throw new IllegalStateException("HTTP_" + code);
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int n;
                while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            connection.disconnect();
        }
    }
}
