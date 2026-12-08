package io.github.huaweiband2oplus.bridge.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

import io.github.huaweiband2oplus.bridge.data.HealthRecord;
import io.github.huaweiband2oplus.bridge.integration.HealthQueueProvider;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * Writes step data into OPPO Health tables 1001 (minute detail) and 1002 (daily stat).
 * Uses reflection to access OPPO Health's internal SportDataStat and SportDataDetail models.
 *
 * Adapted from Miband-OPlusBridge's OHealthStepWriter (AGPL-3.0-or-later).
 */
final class OHealthStepWriter {
    static final int TABLE_STAT = 1002;
    static final int TABLE_DETAIL = 1001;
    static final int DAY_STEP_MODE = -3;
    static final int MINUTE_MODE = 1;
    static final String DEVICE_BAND = "Band";
    static final int CALORIE_SCALE = 1000;
    static final int MINUTES_PER_DAY = 1440;
    private static final long MINUTE_MS = 60_000L;
    private static final int INSERT_CHUNK = 400;
    static final int MAX_MINUTE_STEPS = 350;
    static final long MAX_MINUTE_CALORIES = 65_536L;
    static final int MAX_MINUTE_DISTANCE = 1050;
    private static final String[] COLUMNS = {"recordId", "revision", "record"};

    private final HostContract host;
    private final Class<?> statClass;
    private final Constructor<?> statNew;
    private final Method setAccount, setDevice, setDate, setMode, setSteps, setTimezone;
    private final Method setCalories, setDistance, setMoveAbout, setSync, setUpdated;
    private boolean detailResolved;
    private Class<?> detailClass;
    private Constructor<?> detailNew;
    private Method detailAccount, detailDevice, detailStart, detailEnd, detailSteps, detailCalories;
    private Method detailDistance, detailWorkout, detailMode, detailDisplay, detailType, detailZone;

    OHealthStepWriter(HostContract host) throws ReflectiveOperationException {
        this.host = host;
        statClass = Class.forName("com.heytap.databaseengine.model.SportDataStat", false, host.loader);
        statNew = statClass.getConstructor();
        setAccount = statClass.getMethod("setSsoid", String.class);
        setDevice = statClass.getMethod("setDeviceUniqueId", String.class);
        setDate = statClass.getMethod("setDate", int.class);
        setMode = statClass.getMethod("setSportMode", int.class);
        setSteps = statClass.getMethod("setTotalSteps", int.class);
        setTimezone = statClass.getMethod("setTimezone", String.class);
        setCalories = statClass.getMethod("setTotalCalories", long.class);
        setDistance = statClass.getMethod("setTotalDistance", int.class);
        setMoveAbout = statClass.getMethod("setTotalMoveAboutTimes", int.class);
        setSync = statClass.getMethod("setSyncStatus", int.class);
        setUpdated = statClass.getMethod("setUpdateTimestamp", long.class);
    }

    void write(Context context) throws Exception {
        String account = host.account();
        if (account == null || account.isBlank()) return;
        Object api = host.api();
        if (api == null) throw new IllegalStateException("STEP_IMPORT_NOT_READY");

        String deviceId = host.deviceId();
        if (deviceId == null || deviceId.isBlank()) return;

        List<HealthRecord> records = history(context, account, deviceId);
        if (records.isEmpty()) return;

        // Group by day
        java.util.Map<Integer, List<HealthRecord>> byDay = new java.util.LinkedHashMap<>();
        for (HealthRecord r : records) {
            if (!"steps_day".equals(r.kind) && !"steps_interval".equals(r.kind)) continue;
            ZoneId zone = r.timezone != null ? ZoneId.of(r.timezone) : ZoneId.systemDefault();
            LocalDate day = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(r.startMs), zone);
            int date = day.getYear() * 10000 + day.getMonthValue() * 100 + day.getDayOfMonth();
            byDay.computeIfAbsent(date, k -> new ArrayList<>()).add(r);
        }

        SharedPreferences written = context.getSharedPreferences("hwband-step-import", Context.MODE_PRIVATE);
        int inserted = 0;
        for (var entry : byDay.entrySet()) {
            try {
                if (writeStat(api, account, deviceId, entry.getKey(), entry.getValue(), written)) inserted++;
            } catch (Exception e) {
                log("STEP_STAT_FAIL date=" + entry.getKey() + " " + e);
            }
        }

        // Write minute detail
        int chart = 0;
        for (var entry : byDay.entrySet()) {
            try {
                chart += writeChart(api, account, deviceId, DEVICE_BAND, entry.getKey(), entry.getValue(), records, written);
            } catch (Exception e) {
                log("STEP_CHART_FAIL date=" + entry.getKey() + " " + e);
            }
        }

        // Publish today's steps to sport cache
        publishToday(context, byDay);
        String summary = "HW_STEP_IMPORT days=" + byDay.size() + " inserted=" + inserted + " chart=" + chart;
        log(summary);
    }

    private boolean writeStat(Object api, String account, String device, int date,
                              List<HealthRecord> dayRecords, SharedPreferences written) throws Exception {
        long steps = 0, calories = 0;
        int distance = 0;
        for (HealthRecord r : dayRecords) {
            if (r.value != null) steps += r.value;
            if (r.calories != null) calories += r.calories;
            if (r.distance != null) distance += r.distance.intValue();
        }
        String key = "metric:" + device + ":" + date + ":" + steps + ":" + calories;
        if (key.equals(written.getString("stat_" + device + "_" + date, ""))) return false;

        long dayStart = LocalDate.of(date / 10000, date % 10000 / 100, date % 100)
                .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        long dayEnd = dayStart + 86_400_000L;

        List<?> existing = host.readStepDays(api, account, dayStart, dayEnd, DAY_STEP_MODE);
        if (!covers(existing, device, date, steps)) {
            Object row = statRow(account, device, date, steps, calories, distance, dayStart);
            host.insertRows(api, TABLE_STAT, List.of(row));
            List<?> confirmed = host.readStepDays(api, account, dayStart, dayEnd, DAY_STEP_MODE);
            if (!covers(confirmed, device, date, steps)) {
                throw new IllegalStateException("STEP_STAT_UNCONFIRMED");
            }
        }
        written.edit().putString("stat_" + device + "_" + date, key).commit();
        return true;
    }

    private Object statRow(String account, String device, int date, long steps, long calories, int distance, long ts) throws Exception {
        Object row = statNew.newInstance();
        setAccount.invoke(row, account);
        setDevice.invoke(row, device);
        setDate.invoke(row, date);
        setMode.invoke(row, DAY_STEP_MODE);
        setSteps.invoke(row, (int) Math.min(steps, Integer.MAX_VALUE));
        setCalories.invoke(row, calories * (long) CALORIE_SCALE);
        if (distance > 0 && distance <= Integer.MAX_VALUE) setDistance.invoke(row, distance);
        setSync.invoke(row, 0);
        setUpdated.invoke(row, ts);
        return row;
    }

    private boolean covers(List<?> rows, String device, int date, long steps) throws Exception {
        for (Object row : rows) {
            if (!statClass.isInstance(row)) continue;
            String dev = (String) statClass.getMethod("getDeviceUniqueId").invoke(row);
            int d = (Integer) statClass.getMethod("getDate").invoke(row);
            if (!device.equals(dev) || d != date) continue;
            int s = (Integer) statClass.getMethod("getTotalSteps").invoke(row);
            if (s >= steps) return true;
        }
        return false;
    }

    private int writeChart(Object api, String account, String device, String category,
                           int date, List<HealthRecord> dayRecords, List<HealthRecord> allRecords,
                           SharedPreferences written) throws Exception {
        if (!prepareDetail()) return 0;

        long dayStart = LocalDate.of(date / 10000, date % 10000 / 100, date % 100)
                .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        int[] steps = new int[MINUTES_PER_DAY];
        int[] calories = new int[MINUTES_PER_DAY];
        int[] distance = new int[MINUTES_PER_DAY];
        boolean[] seen = new boolean[MINUTES_PER_DAY];

        for (HealthRecord r : allRecords) {
            if (!"steps_interval".equals(r.kind) || r.startMs < dayStart || r.startMs >= dayStart + 86_400_000L) continue;
            int minute = (int) ((r.startMs - dayStart) / MINUTE_MS);
            if (minute < 0 || minute >= MINUTES_PER_DAY) continue;
            if (r.value != null) steps[minute] = Math.min(steps[minute] + r.value.intValue(), MAX_MINUTE_STEPS);
            if (r.calories != null) calories[minute] = (int) Math.min(calories[minute] + r.calories, MAX_MINUTE_CALORIES);
            if (r.distance != null) distance[minute] = (int) Math.min(distance[minute] + r.distance.intValue(), MAX_MINUTE_DISTANCE);
            seen[minute] = true;
        }

        List<Object> rows = new ArrayList<>();
        for (int minute = 0; minute < MINUTES_PER_DAY; minute++) {
            if (!seen[minute] || (steps[minute] <= 0 && calories[minute] <= 0)) continue;
            rows.add(detailRow(account, device, dayStart, minute, steps[minute], calories[minute], distance[minute]));
        }
        if (rows.isEmpty()) return 0;

        for (int from = 0; from < rows.size(); from += INSERT_CHUNK) {
            host.insertRows(api, TABLE_DETAIL, rows.subList(from, Math.min(rows.size(), from + INSERT_CHUNK)));
        }
        return rows.size();
    }

    private Object detailRow(String account, String device, long dayStart, int minute,
                             int steps, int calories, int distance) throws Exception {
        Object row = detailNew.newInstance();
        detailAccount.invoke(row, account);
        detailDevice.invoke(row, device);
        long start = dayStart + minute * MINUTE_MS;
        detailStart.invoke(row, start);
        detailEnd.invoke(row, start + MINUTE_MS);
        detailSteps.invoke(row, steps);
        detailCalories.invoke(row, (long) calories * CALORIE_SCALE);
        if (distance > 0) detailDistance.invoke(row, distance);
        detailWorkout.invoke(row, steps > 0 ? 1 : 0);
        detailMode.invoke(row, MINUTE_MODE);
        detailDisplay.invoke(row, 1);
        detailType.invoke(row, DEVICE_BAND);
        return row;
    }

    private boolean prepareDetail() {
        if (detailResolved) return detailClass != null;
        detailResolved = true;
        try {
            detailClass = Class.forName("com.heytap.databaseengine.model.SportDataDetail", false, host.loader);
            detailNew = detailClass.getConstructor();
            detailAccount = detailClass.getMethod("setSsoid", String.class);
            detailDevice = detailClass.getMethod("setDeviceUniqueId", String.class);
            detailStart = detailClass.getMethod("setStartTimestamp", long.class);
            detailEnd = detailClass.getMethod("setEndTimestamp", long.class);
            detailSteps = detailClass.getMethod("setSteps", int.class);
            detailCalories = detailClass.getMethod("setCalories", long.class);
            detailDistance = detailClass.getMethod("setDistance", int.class);
            detailWorkout = detailClass.getMethod("setWorkout", int.class);
            detailMode = detailClass.getMethod("setSportMode", int.class);
            detailDisplay = detailClass.getMethod("setDisplay", int.class);
            detailType = detailClass.getMethod("setDeviceType", String.class);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void publishToday(Context context, java.util.Map<Integer, List<HealthRecord>> byDay) {
        ZoneId zone = ZoneId.systemDefault();
        LocalDate now = LocalDate.now(zone);
        int today = now.getYear() * 10000 + now.getMonthValue() * 100 + now.getDayOfMonth();
        List<HealthRecord> todayRecords = byDay.get(today);
        if (todayRecords == null) return;
        long steps = 0;
        for (HealthRecord r : todayRecords) if (r.value != null) steps += r.value;
        if (steps <= 0) return;

        try {
            Class<?> adapter = Class.forName(
                    "com.heytap.health.core.provider.adapter.open.SportDataAdapter", false, host.loader);
            Object result = adapter.getMethod("querySportData", Context.class).invoke(null, context);
            if (!(result instanceof Bundle bundle)) return;
            long shown = bundle.getLong("step", 0);
            if (steps <= shown) return;
            android.content.ContentValues values = new android.content.ContentValues();
            values.put("step", steps);
            adapter.getMethod("updateSportData", Context.class, android.content.ContentValues.class)
                    .invoke(null, context, values);
        } catch (Throwable ignored) {}
    }

    private List<HealthRecord> history(Context context, String account, String device) throws Exception {
        List<HealthRecord> records = new ArrayList<>();
        for (String kind : new String[]{"steps_day", "steps_interval"}) {
            String after = null;
            for (;;) {
                Uri uri = after == null ? HealthQueueProvider.RECORDS_URI
                        : HealthQueueProvider.RECORDS_URI.buildUpon().appendQueryParameter("after", after).build();
                try (Cursor rows = context.getContentResolver().query(uri, COLUMNS,
                        "account=? AND deviceId=? AND kind=?", new String[]{account, device, kind}, null)) {
                    if (rows == null) break;
                    int count = 0;
                    while (rows.moveToNext()) {
                        records.add(HealthRecord.fromJson(new org.json.JSONObject(rows.getString(2))));
                        after = rows.getString(0);
                        count++;
                    }
                    if (count < 200) break;
                }
            }
        }
        return records;
    }

    private static void log(String msg) {
        android.util.Log.i("HuaweiBandOPlus", msg);
    }
}
