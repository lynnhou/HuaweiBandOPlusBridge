// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.service;

import android.content.Context;
import android.content.pm.PackageManager;
import android.health.connect.HealthConnectException;
import android.health.connect.HealthConnectManager;
import android.health.connect.HealthPermissions;
import android.health.connect.datatypes.Device;
import android.health.connect.datatypes.HeartRateRecord;
import android.health.connect.datatypes.Metadata;
import android.health.connect.datatypes.OxygenSaturationRecord;
import android.health.connect.datatypes.Record;
import android.health.connect.datatypes.RestingHeartRateRecord;
import android.health.connect.datatypes.SleepSessionRecord;
import android.health.connect.datatypes.StepsRecord;
import android.health.connect.datatypes.units.Percentage;
import android.os.Handler;
import android.os.Looper;
import android.os.OutcomeReceiver;
import android.os.UserManager;
import androidx.core.content.ContextCompat;
import io.github.huaweiband2oplus.bridge.oppo.data.BindingStore;
import io.github.huaweiband2oplus.bridge.oppo.data.HealthRecord;
import io.github.huaweiband2oplus.bridge.oppo.data.HealthRecordStore;
import io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs;
import io.github.huaweiband2oplus.bridge.oppo.protocol.BandHistoryParser;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Mirrors durable bridge health rows into the system Health Connect store.
 *
 * <p>The source rows stay authoritative. Stable client record ids and source revisions make a
 * repeated sync replace the same Health Connect record instead of stacking duplicates.</p>
 */
public final class HealthConnectSync {
    public static final String[] PERMISSIONS = {
            HealthPermissions.WRITE_STEPS,
            HealthPermissions.WRITE_HEART_RATE,
            HealthPermissions.WRITE_RESTING_HEART_RATE,
            HealthPermissions.WRITE_OXYGEN_SATURATION,
            HealthPermissions.WRITE_SLEEP
    };
    private static final String PREFS = "health-connect";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_LAST_ATTEMPT = "lastAttemptMs";
    private static final String KEY_LAST_SUCCESS = "lastSuccessMs";
    private static final String KEY_LAST_COUNT = "lastCount";
    private static final String KEY_LAST_ERROR = "lastError";
    private static final int BACKFILL_DAYS = 90;
    private static final int BATCH_SIZE = 250;
    private static final long AUTO_SYNC_INTERVAL_MS = 30L * 60L * 1000L;
    private static final long INSERT_TIMEOUT_SECONDS = 45;
    private static final AtomicBoolean RUNNING = new AtomicBoolean();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "HealthConnectSync");
        thread.setDaemon(true);
        return thread;
    });

    private HealthConnectSync() { }

    public record Result(boolean ok, int records, String code) {
        public static Result success(int records) {
            return new Result(true, records, "");
        }

        public static Result interrupted(String code) {
            return new Result(false, 0, code == null ? "HEALTH_CONNECT_SYNC_INTERRUPTED" : code);
        }
    }

    @FunctionalInterface
    public interface Callback {
        void finished(Result result);
    }

    public static boolean enabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    public static boolean setEnabled(Context context, boolean enabled) {
        return prefs(context).edit().putBoolean(KEY_ENABLED, enabled).commit();
    }

    public static boolean available(Context context) {
        try {
            return context.getSystemService(HealthConnectManager.class) != null;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    public static boolean permissionsGranted(Context context) {
        for (String permission : PERMISSIONS) {
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    public static boolean running() {
        return RUNNING.get();
    }

    public static long lastSuccessMs(Context context) {
        return prefs(context).getLong(KEY_LAST_SUCCESS, 0);
    }

    public static int lastCount(Context context) {
        return prefs(context).getInt(KEY_LAST_COUNT, 0);
    }

    public static String lastError(Context context) {
        return prefs(context).getString(KEY_LAST_ERROR, "");
    }

    /** Called by the foreground service and home activity; the persisted cooldown prevents a storm. */
    public static void requestIfDue(Context context) {
        requestIfDue(context, null);
    }

    public static void requestIfDue(Context context, Callback callback) {
        if (!enabled(context) || !available(context) || !permissionsGranted(context)) return;
        long lastAttempt = prefs(context).getLong(KEY_LAST_ATTEMPT, 0);
        if (System.currentTimeMillis() - lastAttempt < AUTO_SYNC_INTERVAL_MS) return;
        request(context, false, callback);
    }

    public static void request(Context context, boolean userInitiated, Callback callback) {
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        final Context target = app;
        if (!enabled(target)) {
            finish(callback, Result.interrupted("HEALTH_CONNECT_DISABLED"));
            return;
        }
        if (!available(target)) {
            finish(callback, Result.interrupted("HEALTH_CONNECT_UNAVAILABLE"));
            return;
        }
        if (!permissionsGranted(target)) {
            finish(callback, Result.interrupted("HEALTH_CONNECT_PERMISSION_REQUIRED"));
            return;
        }
        if (!RUNNING.compareAndSet(false, true)) {
            finish(callback, Result.interrupted("HEALTH_CONNECT_BUSY"));
            return;
        }
        final long attemptAt = System.currentTimeMillis();
        prefs(target).edit().putLong(KEY_LAST_ATTEMPT, attemptAt).apply();
        WORKER.execute(() -> {
            Result result;
            try {
                result = run(target, userInitiated ? BACKFILL_DAYS : incrementalDays(target));
            } catch (Throwable failure) {
                result = Result.interrupted(errorCode(failure));
            } finally {
                RUNNING.set(false);
            }
            LocalPrefs.Editor state = prefs(target).edit()
                    .putLong(KEY_LAST_ATTEMPT, attemptAt)
                    .putInt(KEY_LAST_COUNT, result.records());
            if (result.ok()) {
                state.putLong(KEY_LAST_SUCCESS, System.currentTimeMillis()).remove(KEY_LAST_ERROR);
            } else {
                state.putString(KEY_LAST_ERROR, result.code());
            }
            state.commit();
            finish(callback, result);
        });
    }

    private static void finish(Callback callback, Result result) {
        if (callback == null) return;
        MAIN.post(() -> callback.finished(result));
    }

    private static int incrementalDays(Context context) {
        long lastSuccess = lastSuccessMs(context);
        if (lastSuccess <= 0) return BACKFILL_DAYS;
        long days = TimeUnit.MILLISECONDS.toDays(System.currentTimeMillis() - lastSuccess) + 3;
        return (int) Math.max(7, Math.min(BACKFILL_DAYS, days));
    }

    private static Result run(Context context, int days) {
        UserManager users = context.getSystemService(UserManager.class);
        if (users != null && !users.isUserUnlocked()) {
            return Result.interrupted("HEALTH_CONNECT_USER_LOCKED");
        }
        HealthConnectManager manager = context.getSystemService(HealthConnectManager.class);
        if (manager == null) return Result.interrupted("HEALTH_CONNECT_UNAVAILABLE");
        BindingStore.Identity binding;
        try {
            binding = new BindingStore(context).readIdentity();
        } catch (Exception unavailable) {
            return Result.interrupted("HEALTH_CONNECT_NO_BINDING");
        }
        if (binding == null || binding.deviceId().isBlank()) {
            return Result.interrupted("HEALTH_CONNECT_NO_BINDING");
        }
        String deviceId = binding.deviceId();
        String model = LocalPrefs.open(context, "band-state").getString("name", "手环");
        ZoneId zone = ZoneId.systemDefault();
        LocalDate endDate = LocalDate.now(zone).plusDays(1);
        LocalDate startDate = endDate.minusDays(Math.max(1, days));
        List<Record> records = new ArrayList<>();
        boolean accountReady;
        try (HealthRecordStore store = new HealthRecordStore(context)) {
            accountReady = store.confirmedAccountHash() != null;
            if (accountReady) {
                for (LocalDate date = startDate; date.isBefore(endDate); date = date.plusDays(1)) {
                    long dayStart = date.atStartOfDay(zone).toInstant().toEpochMilli();
                    long dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
                    addSteps(records, store, deviceId, model, dayStart, dayEnd, zone);
                    addHeartRate(records, store, deviceId, model, dayStart, dayEnd, zone);
                    addOxygenSaturation(records, store, deviceId, model, dayStart, dayEnd, zone);
                }
            }
            addSleep(records, store, deviceId, model,
                    startDate.minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
                    endDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli());
        }
        if (!accountReady && records.isEmpty()) {
            return Result.interrupted("HEALTH_CONNECT_NO_ACCOUNT");
        }
        int written = 0;
        for (int offset = 0; offset < records.size(); offset += BATCH_SIZE) {
            insertBatch(manager, context,
                    records.subList(offset, Math.min(records.size(), offset + BATCH_SIZE)));
            written += Math.min(BATCH_SIZE, records.size() - offset);
        }
        io.github.huaweiband2oplus.bridge.oppo.data.SessionLog.line(
                context, "health connect synced records=" + written + " days=" + days);
        return Result.success(written);
    }

    private static void addSteps(List<Record> out, HealthRecordStore store, String deviceId,
            String model, long dayStart, long dayEnd, ZoneId systemZone) {
        List<HealthRecord> source = new ArrayList<>();
        try {
            source.addAll(store.storedRecords(deviceId, "steps_day", dayStart, dayEnd));
            source.addAll(store.storedRecords(deviceId, "steps_interval", dayStart, dayEnd));
        } catch (Exception unavailable) {
            return;
        }
        long version = revisionOf(source);
        for (BandHistoryParser.StepDay day : BandHistoryParser.stepDays(source)) {
            if (day.steps <= 0 || day.startMs < dayStart || day.startMs >= dayEnd) continue;
            ZoneId zone = safeZone(day.timezone, systemZone);
            LocalDate date = dateOf(day.date);
            if (date == null) continue;
            long start = date.atStartOfDay(zone).toInstant().toEpochMilli();
            long end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
            ZoneOffset offset = date.atStartOfDay(zone).getOffset();
            try {
                out.add(new StepsRecord.Builder(metadata("miband-steps-" + start, version, model),
                        Instant.ofEpochMilli(start), Instant.ofEpochMilli(end), day.steps)
                        .setStartZoneOffset(offset)
                        .setEndZoneOffset(offset)
                        .build());
            } catch (RuntimeException unsupported) {
                logSkipped("steps", unsupported);
            }
        }
    }

    private static void addHeartRate(List<Record> out, HealthRecordStore store, String deviceId,
            String model, long dayStart, long dayEnd, ZoneId zone) {
        List<HealthRecord> source;
        try {
            source = store.storedRecords(deviceId, "heart_rate", dayStart, dayEnd);
        } catch (Exception unavailable) {
            return;
        }
        TreeMap<Long, Long> samples = new TreeMap<>();
        long version = revisionOf(source);
        for (HealthRecord record : source) {
            if (record.value == null) continue;
            if (record.startMs < dayStart || record.startMs >= dayEnd) continue;
            long bpm = record.value.longValue();
            if (bpm < 1 || bpm > 300) continue;
            if ("resting".equals(record.measurementMode)) {
                ZoneOffset offset = offsetAt(record.startMs, zone);
                try {
                    RestingHeartRateRecord.Builder builder = new RestingHeartRateRecord.Builder(
                            metadata("miband-resting-" + stableId(record.recordId),
                                    record.revision, model),
                            Instant.ofEpochMilli(record.startMs), bpm);
                    if (offset != null) builder.setZoneOffset(offset);
                    out.add(builder.build());
                } catch (RuntimeException unsupported) {
                    logSkipped("resting", unsupported);
                }
                continue;
            }
            if ("walking".equals(record.measurementMode)) continue;
            samples.put(record.startMs, bpm);
        }
        if (samples.isEmpty()) return;
        long start = samples.firstKey();
        long end = Math.max(start + 60_000L, samples.lastKey() + 60_000L);
        List<HeartRateRecord.HeartRateSample> heartSamples = new ArrayList<>(samples.size());
        for (Map.Entry<Long, Long> sample : samples.entrySet()) {
            heartSamples.add(new HeartRateRecord.HeartRateSample(
                    sample.getValue(), Instant.ofEpochMilli(sample.getKey())));
        }
        ZoneOffset offset = offsetAt(start, zone);
        try {
            HeartRateRecord.Builder builder = new HeartRateRecord.Builder(
                    metadata("miband-heart-" + start, version, model),
                    Instant.ofEpochMilli(start), Instant.ofEpochMilli(end), heartSamples);
            if (offset != null) {
                builder.setStartZoneOffset(offset).setEndZoneOffset(offset);
            }
            out.add(builder.build());
        } catch (RuntimeException unsupported) {
            logSkipped("heart", unsupported);
        }
    }

    private static void addSleep(List<Record> out, HealthRecordStore store, String deviceId,
            String model, long start, long end) {
        List<HealthRecord> sessions;
        List<HealthRecord> stages;
        try {
            sessions = store.storedRecords(deviceId, "sleep_interval", start, end);
            stages = store.storedRecords(deviceId, "sleep_stage", start, end);
        } catch (Exception unavailable) {
            return;
        }
        for (HealthRecord session : sessions) {
            List<SleepSessionRecord.Stage> sleepStages = new ArrayList<>();
            long version = session.revision;
            for (HealthRecord stage : stages) {
                if (stage.stage == null || stage.endMs <= session.startMs
                        || stage.startMs >= session.endMs) continue;
                version = Math.max(version, stage.revision);
                long stageStart = Math.max(session.startMs, stage.startMs);
                long stageEnd = Math.min(session.endMs, stage.endMs);
                if (stageEnd <= stageStart) continue;
                sleepStages.add(new SleepSessionRecord.Stage(
                        Instant.ofEpochMilli(stageStart), Instant.ofEpochMilli(stageEnd),
                        HealthConnectStages.stageType(stage.stage)));
            }
            sleepStages.sort(Comparator.comparing(SleepSessionRecord.Stage::getStartTime));
            ZoneOffset startOffset = offsetAt(session.startMs, ZoneId.systemDefault());
            ZoneOffset endOffset = offsetAt(session.endMs, ZoneId.systemDefault());
            try {
                SleepSessionRecord.Builder builder = new SleepSessionRecord.Builder(
                        metadata("miband-sleep-" + stableId(session.recordId), version, model),
                        Instant.ofEpochMilli(session.startMs), Instant.ofEpochMilli(session.endMs));
                if (!sleepStages.isEmpty()) builder.setStages(sleepStages);
                if (startOffset != null) builder.setStartZoneOffset(startOffset);
                if (endOffset != null) builder.setEndZoneOffset(endOffset);
                out.add(builder.build());
            } catch (RuntimeException unsupported) {
                logSkipped("sleep", unsupported);
            }
        }
    }

    private static void addOxygenSaturation(List<Record> out, HealthRecordStore store,
            String deviceId, String model, long dayStart, long dayEnd, ZoneId zone) {
        List<HealthRecord> source;
        try {
            source = store.storedRecords(deviceId, "spo2", dayStart, dayEnd);
        } catch (Exception unavailable) {
            return;
        }
        for (HealthRecord record : source) {
            if (!record.hostAccepts()) continue;
            if (record.startMs < dayStart || record.startMs >= dayEnd) continue;
            ZoneOffset offset = offsetAt(record.startMs, zone);
            try {
                OxygenSaturationRecord.Builder builder = new OxygenSaturationRecord.Builder(
                        metadata("miband-spo2-" + stableId(record.recordId),
                                record.revision, model),
                        Instant.ofEpochMilli(record.startMs),
                        Percentage.fromValue(record.value.doubleValue()));
                if (offset != null) builder.setZoneOffset(offset);
                out.add(builder.build());
            } catch (RuntimeException unsupported) {
                logSkipped("spo2", unsupported);
            }
        }
    }

    private static Metadata metadata(String clientRecordId, long version, String model) {
        Device device = new Device.Builder()
                .setManufacturer("Xiaomi")
                .setModel(model)
                .setType(Device.DEVICE_TYPE_FITNESS_BAND)
                .build();
        return new Metadata.Builder()
                .setClientRecordId(clientRecordId)
                .setClientRecordVersion(Math.max(1, version))
                .setRecordingMethod(Metadata.RECORDING_METHOD_AUTOMATICALLY_RECORDED)
                .setDevice(device)
                .build();
    }

    private static void insertBatch(HealthConnectManager manager, Context context, List<Record> batch) {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        manager.insertRecords(batch, ContextCompat.getMainExecutor(context),
                new OutcomeReceiver<>() {
                    @Override public void onResult(android.health.connect.InsertRecordsResponse result) {
                        done.countDown();
                    }

                    @Override public void onError(HealthConnectException error) {
                        failure.set(error);
                        done.countDown();
                    }
                });
        try {
            if (!done.await(INSERT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("HEALTH_CONNECT_TIMEOUT");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("HEALTH_CONNECT_INTERRUPTED", interrupted);
        }
        if (failure.get() != null) throw new IllegalStateException(errorCode(failure.get()), failure.get());
    }

    private static String errorCode(Throwable failure) {
        Throwable cause = failure;
        while (cause != null) {
            if (cause instanceof HealthConnectException health) {
                return switch (health.getErrorCode()) {
                    case HealthConnectException.ERROR_SECURITY ->
                            "HEALTH_CONNECT_PERMISSION_REQUIRED";
                    case HealthConnectException.ERROR_RATE_LIMIT_EXCEEDED ->
                            "HEALTH_CONNECT_RATE_LIMIT";
                    case HealthConnectException.ERROR_DATA_SYNC_IN_PROGRESS ->
                            "HEALTH_CONNECT_BUSY";
                    case HealthConnectException.ERROR_UNSUPPORTED_OPERATION ->
                            "HEALTH_CONNECT_UNAVAILABLE";
                    case HealthConnectException.ERROR_IO -> "HEALTH_CONNECT_IO";
                    default -> "HEALTH_CONNECT_SYNC_INTERRUPTED";
                };
            }
            if (cause instanceof SecurityException) return "HEALTH_CONNECT_PERMISSION_REQUIRED";
            cause = cause.getCause();
        }
        String message = failure == null ? "" : failure.getMessage();
        if (message != null && message.startsWith("HEALTH_CONNECT_")) return message;
        return "HEALTH_CONNECT_SYNC_INTERRUPTED";
    }

    private static long revisionOf(List<HealthRecord> records) {
        long version = 1;
        for (HealthRecord record : records) version = Math.max(version, record.revision);
        return version;
    }

    private static LocalDate dateOf(int numeric) {
        try {
            return LocalDate.of(numeric / 10_000, numeric / 100 % 100, numeric % 100);
        } catch (DateTimeException invalid) {
            return null;
        }
    }

    private static ZoneId safeZone(String timezone, ZoneId fallback) {
        if (timezone == null || timezone.isBlank()) return fallback;
        try {
            return ZoneId.of(timezone);
        } catch (DateTimeException invalid) {
            return fallback;
        }
    }

    private static ZoneOffset offsetAt(long timeMs, ZoneId zone) {
        try {
            return zone.getRules().getOffset(Instant.ofEpochMilli(timeMs));
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static String stableId(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (Exception unavailable) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private static LocalPrefs prefs(Context context) {
        return LocalPrefs.open(context, PREFS);
    }

    private static void logSkipped(String kind, RuntimeException failure) {
        android.util.Log.w("OplusBandBridge",
                "health connect skipped " + kind + " " + failure.getClass().getSimpleName(),
                failure);
    }
}
