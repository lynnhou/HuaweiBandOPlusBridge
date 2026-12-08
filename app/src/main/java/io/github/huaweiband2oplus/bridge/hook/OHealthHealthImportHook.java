package io.github.huaweiband2oplus.bridge.hook;

import android.content.Context;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import io.github.huaweiband2oplus.bridge.data.HealthRecord;
import io.github.huaweiband2oplus.bridge.data.HealthRecordStore;
import io.github.huaweiband2oplus.bridge.integration.DeviceCardProvider;
import io.github.huaweiband2oplus.bridge.integration.HealthQueueProvider;

import java.lang.reflect.Method;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Main import orchestrator: drains health records from local store to OPPO Health.
 * Observes ContentResolver changes and triggers import on new data.
 *
 * Adapted from Miband-OPlusBridge's OHealthHealthImportHook (AGPL-3.0-or-later).
 */
public final class OHealthHealthImportHook {
    private static final String HOST = "com.heytap.health";
    private static final String[] COLUMNS = {"recordId", "revision", "record"};
    private static final long FAILURE_COOLDOWN_MS = 60_000;
    private static OHealthHealthImportHook installed;
    private final Context context;
    private final HostContract host;
    private final OHealthStepWriter steps;
    private final OHealthHealthModels[] models;
    private final Handler worker;
    private final ImportTrigger trigger = new ImportTrigger();
    private final AtomicLong accountEpoch = new AtomicLong();
    private long retryAfter;
    private String lastFailure;
    private final Runnable work = this::runScheduled;

    private OHealthHealthImportHook(Context context, HostContract host, OHealthStepWriter stepWriter) {
        Context app = context.getApplicationContext();
        this.context = app == null ? context : app;
        this.host = host;
        this.steps = stepWriter;
        HandlerThread thread = new HandlerThread("HuaweiHealthImport");
        thread.start();
        worker = new Handler(thread.getLooper());
        try {
            models = new OHealthHealthModels[]{
                new OHealthHealthModels(OHealthHealthModels.Kind.HEART, host.loader),
                new OHealthHealthModels(OHealthHealthModels.Kind.OXYGEN, host.loader),
                new OHealthHealthModels(OHealthHealthModels.Kind.STRESS, host.loader),
            };
        } catch (Exception e) {
            throw new RuntimeException("MODEL_INIT_FAILED", e);
        }
    }

    public static synchronized void install(Context context, ClassLoader loader) throws Exception {
        if (installed != null) return;
        if (!HOST.equals(context.getPackageName())) return;
        String process = android.app.Application.getProcessName();
        if (!HOST.equals(process)) {
            log("IMPORT_SKIPPED process=" + process);
            return;
        }
        HostContract contract = new HostContract(loader, context);
        OHealthStepWriter stepWriter = null;
        try {
            stepWriter = new OHealthStepWriter(contract);
        } catch (Exception e) {
            log("STEP_CONTRACT_UNAVAILABLE");
        }
        OHealthHealthImportHook hook = new OHealthHealthImportHook(context, contract, stepWriter);
        hook.observe();
        installed = hook;
        hook.request();
        log("IMPORT_HOOK_INSTALLED");
    }

    private void observe() {
        // Observe health queue provider for new records
        try {
            context.getContentResolver().registerContentObserver(
                    HealthQueueProvider.RECORDS_URI, true,
                    new ContentObserver(null) {
                        @Override
                        public void onChange(boolean selfChange) {
                            if (trigger.onProviderChange(true, SystemClock.elapsedRealtime())) worker.post(work);
                        }
                    });
        } catch (Exception ignored) {}

        // Observe device card provider
        try {
            context.getContentResolver().registerContentObserver(
                    DeviceCardProvider.URI, false,
                    new ContentObserver(worker) {
                        @Override
                        public void onChange(boolean selfChange) {
                            worker.post(OHealthHealthImportHook.this::safeDrain);
                        }
                    });
        } catch (Exception ignored) {}

        // Observe step repaired
        try {
            context.getContentResolver().registerContentObserver(
                    HealthQueueProvider.STEP_REPAIRED_URI, false,
                    new ContentObserver(worker) {
                        @Override
                        public void onChange(boolean selfChange) {
                            worker.post(work);
                        }
                    });
        } catch (Exception ignored) {}
    }

    private void request() {
        if (trigger.request()) worker.post(work);
    }

    private void runScheduled() {
        long delay = retryAfter - SystemClock.elapsedRealtime();
        if (delay > 0) {
            worker.postDelayed(work, delay);
            return;
        }
        trigger.beginRun();
        try {
            ensureAccount();
            if (host.account() == null || host.account().isBlank()) {
                scheduleRetry(5_000);
                return;
            }
            // Drain pending records
            drain();
            // Write step data
            if (steps != null) steps.write(context);
            lastFailure = null;
        } catch (Exception e) {
            scheduleRetry(transientImport(e) ? 2_000 : FAILURE_COOLDOWN_MS);
            logImportFailure(e);
        } finally {
            if (trigger.finishRun(true)) worker.post(work);
        }
    }

    private void safeDrain() {
        try {
            drain();
        } catch (Exception e) {
            logImportFailure(e);
        }
    }

    private void drain() throws Exception {
        String account = host.account();
        if (account == null || account.isBlank()) return;
        String deviceId = host.deviceId();
        if (deviceId == null || deviceId.isBlank()) return;

        HealthRecordStore store = HealthRecordStore.get(context);
        List<HealthRecord> page = store.pending(deviceId);
        if (page.isEmpty()) return;

        Object api = host.api();
        if (api == null) throw new IllegalStateException("IMPORT_NOT_READY");

        // Group by kind and day
        Map<Batch, List<HealthRecord>> groups = new LinkedHashMap<>();
        for (HealthRecord record : page) {
            OHealthHealthModels.Kind kind;
            try {
                kind = OHealthHealthModels.Kind.of(record);
            } catch (IllegalArgumentException unsupported) {
                continue; // Skip unsupported kinds (handled by step writer separately)
            }
            ZoneId zone = record.timezone != null ? ZoneId.of(record.timezone) : ZoneId.systemDefault();
            java.time.LocalDate day = java.time.LocalDate.ofInstant(
                    java.time.Instant.ofEpochMilli(record.startMs), zone);
            groups.computeIfAbsent(new Batch(kind, day), k -> new ArrayList<>()).add(record);
        }

        List<HealthRecord> confirmed = new ArrayList<>();
        for (Map.Entry<Batch, List<HealthRecord>> group : groups.entrySet()) {
            OHealthHealthModels model = modelOf(group.getKey().kind);
            List<HealthRecord> records = group.getValue();
            List<Object> rows = new ArrayList<>();
            for (HealthRecord record : records) {
                rows.add(model.create(account, record));
            }
            if (!rows.isEmpty()) {
                host.insertRows(api, model.kind.table, rows);
                host.syncCloud(api, model.kind.table);
                confirmed.addAll(records);
            }
        }

        // Also handle heart rate live data
        if (confirmed.isEmpty()) {
            // Try writing heart rate from live data
            writeLiveHeartRate(api, account, deviceId);
        }

        if (!confirmed.isEmpty()) {
            store.markImported(confirmed.stream().map(r -> r.recordId).toList());
        }
    }

    private void writeLiveHeartRate(Object api, String account, String deviceId) throws Exception {
        Bundle band = OHealthDeviceHook.registeredSnapshot();
        if (band == null) return;
        int heart = band.getInt("heartRate", -1);
        long at = band.getLong("heartRateAtMs", 0);
        if (heart < 40 || heart > 220 || at <= 0) return;

        HealthRecord record = new HealthRecord(
                "live-heart-" + at, deviceId, "heart_rate",
                at, at + 60_000L, (long) heart, null, null,
                ZoneId.systemDefault().getId(), 1, "continuous");

        OHealthHealthModels model = modelOf(OHealthHealthModels.Kind.HEART);
        List<Object> rows = List.of(model.create(account, record));
        host.insertRows(api, model.kind.table, rows);
        host.syncCloud(api, model.kind.table);
    }

    private OHealthHealthModels modelOf(OHealthHealthModels.Kind kind) {
        for (OHealthHealthModels m : models) {
            if (m.kind == kind) return m;
        }
        return null;
    }

    private void ensureAccount() {
        if (host.account() != null && !host.account().isBlank()) return;
        host.setAccount(null);
        log("ACCOUNT_UNAVAILABLE");
    }

    private boolean scheduleRetry(long wait) {
        retryAfter = SystemClock.elapsedRealtime() + wait;
        worker.postDelayed(work, wait);
        return true;
    }

    private static boolean transientImport(Throwable failure) {
        String reason = failure.getMessage();
        return "IMPORT_NOT_READY".equals(reason) || "SLEEP_DEVICE_NOT_READY".equals(reason);
    }

    private void logImportFailure(Throwable failure) {
        String detail = failure.getClass().getSimpleName();
        if (failure.getMessage() != null) detail += " " + failure.getMessage();
        if (!detail.equals(lastFailure)) log("IMPORT_" + detail);
        lastFailure = detail;
    }

    private static void log(String msg) {
        android.util.Log.i("HuaweiBandOPlus", msg);
    }

    private record Batch(OHealthHealthModels.Kind kind, java.time.LocalDate day) {}

    private static final class ImportTrigger {
        private long lastRun = 0;
        private long lastProviderChange = 0;
        private boolean running = false;
        private boolean selfAck = false;

        boolean request() {
            long now = SystemClock.elapsedRealtime();
            if (now - lastRun < 3_000) return false;
            lastRun = now;
            return true;
        }

        boolean onProviderChange(boolean records, long now) {
            if (records && now - lastProviderChange > 1_000) {
                lastProviderChange = now;
                return true;
            }
            return false;
        }

        void beginRun() { running = true; }
        void beginSelfAck() { selfAck = true; }
        boolean endSelfAck(boolean notified, long now) {
            selfAck = false;
            return notified && now - lastProviderChange > 1_000;
        }
        boolean finishRun(boolean retry) {
            running = false;
            return retry;
        }
    }
}
