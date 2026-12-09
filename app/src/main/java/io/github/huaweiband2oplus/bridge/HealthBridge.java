package io.github.huaweiband2oplus.bridge;

import android.content.Context;
import android.util.Log;

import io.github.bandbridge.core.BandSession;
import io.github.huaweiband2oplus.bridge.oppo.data.HealthRecordStore;
import io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs;
import io.github.huaweiband2oplus.bridge.oppo.hook.OHealthSleepPlan;
import io.github.huaweiband2oplus.bridge.oppo.integration.HealthQueueProvider;
import io.github.huaweiband2oplus.bridge.oppo.protocol.BandHistoryParser.Measurement;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Locale;

/**
 * Converts bandcore's minute archive into the normalised measurement queue consumed by the
 * OPPO Health hook, then wakes the hook through the queue provider's notification URIs.
 *
 * <p>Important: {@code Measurement} requires a 64-char lowercase SHA-256 hex
 * {@code sourceFingerprint}. Earlier versions passed a plain string here; every single
 * enqueue then threw inside {@code fromJson} and was swallowed, which is why the UI always
 * reported "0 new records". Also, the hook listens to {@link HealthQueueProvider#URI} with a
 * ContentObserver, so writing the SQLite queue alone is not enough - it must be notified.</p>
 */
public final class HealthBridge {
    private static final String TAG = "HuaweiOplusBridge";
    private static final long DAY_MS = 86_400_000L;
    private static final long MINUTE_MS = 60_000L;
    private static final long LOOKBACK_MS = 3L * DAY_MS;

    private HealthBridge() {}

    /** One sync round, kept visible in the UI so a broken data plane is never silent again. */
    private static final class Stats {
        int samples, nights, written, duplicates, failed;
        String firstError;
    }

    public static void sync(Context context, BandSession session) {
        Stats stats = new Stats();
        try {
            String deviceId = BridgePrefs.deviceId(context);
            String mac = BridgePrefs.mac(context);
            publishDeviceCard(context, deviceId, mac, session);

            HealthRecordStore store = BridgeApplication.store(context);
            String account = store.accountState();
            if (!"ACCOUNT_CONFIRMED".equals(account)) {
                BridgePrefs.setStatus(context, "等待 OPPO 健康账户确认（" + account + "）· 打开一次 OPPO 健康");
                return;
            }

            long now = System.currentTimeMillis();
            long fromSec = (now - LOOKBACK_MS) / 1000L;
            long toSec = (now + MINUTE_MS) / 1000L;
            JSONObject samples = session.samples().query(fromSec, toSec);
            JSONArray t = samples.optJSONArray("t");
            JSONArray hr = samples.optJSONArray("hr");
            JSONArray spo = samples.optJSONArray("spo");
            JSONArray steps = samples.optJSONArray("steps");
            JSONArray rhr = samples.optJSONArray("rhr");
            stats.samples = t == null ? 0 : t.length();

            if (t != null && hr != null && spo != null && steps != null && rhr != null) {
                String zone = ZoneId.systemDefault().getId();
                long[] daySteps = new long[4];
                long[] dayStart = new long[4];
                for (int i = 0; i < t.length(); i++) {
                    long start = t.optLong(i);
                    int slot = daySlot(start);
                    if (slot >= 0) {
                        dayStart[slot] = dayStart(start);
                        daySteps[slot] += Math.max(0, steps.optInt(i));
                    }
                    int step = steps.optInt(i);
                    if (step > 0) {
                        enqueue(store, deviceId, "steps_interval", start, start + MINUTE_MS,
                                step, "continuous", zone, false, null, stats);
                    }
                    int heart = hr.optInt(i);
                    if (heart >= 40 && heart <= 220) {
                        enqueue(store, deviceId, "heart_rate", start, start + MINUTE_MS,
                                heart, "continuous", zone, false, null, stats);
                    }
                    int oxygen = spo.optInt(i);
                    if (oxygen >= 60 && oxygen <= 100) {
                        enqueue(store, deviceId, "spo2", start, start + MINUTE_MS,
                                oxygen, "continuous", zone, false, null, stats);
                    }
                }
                for (int s = 0; s < daySteps.length; s++) {
                    if (daySteps[s] > 0) {
                        long start = dayStart[s];
                        enqueue(store, deviceId, "steps_day", start, start + DAY_MS,
                                daySteps[s], "continuous", zone, false, null, stats);
                    }
                }
                for (int i = 0; i < rhr.length(); i++) {
                    int rest = rhr.optInt(i);
                    if (rest < 40 || rest > 220) continue;
                    long at = t.optLong(i) + 12L * 3_600_000L;
                    // Resting HR is a daily point: a 1 ms window is required by HealthRecord.
                    enqueue(store, deviceId, "heart_rate", at, at + 1,
                            rest, "resting", zone, false, null, stats);
                }
            }
            syncSleep(context, store, deviceId, session, stats);

            if (stats.written > 0) notifyHook(context);
            BridgePrefs.setStatus(context, renderStatus(stats, session, store));
            Log.i(TAG, "health sync samples=" + stats.samples + " nights=" + stats.nights
                    + " written=" + stats.written + " duplicate=" + stats.duplicates
                    + " failed=" + stats.failed + " firstError=" + stats.firstError);
        } catch (Throwable failure) {
            Log.w(TAG, "health sync failed: " + failure, failure);
            BridgePrefs.setStatus(context, "同步异常：" + failure.getClass().getSimpleName());
        }
    }

    /** Wake the OPPO Health hook: it observes these URIs to drain the queue. */
    private static void notifyHook(Context context) {
        try {
            context.getApplicationContext().getContentResolver()
                    .notifyChange(HealthQueueProvider.URI, null);
            context.getApplicationContext().getContentResolver()
                    .notifyChange(HealthQueueProvider.RECORDS_URI, null);
        } catch (Throwable ignored) {
            Log.w(TAG, "queue notify failed", ignored);
        }
    }

    private static String renderStatus(Stats stats, BandSession session, HealthRecordStore store) {
        String model = session.model().isEmpty() ? "华为手环" : session.model();
        StringBuilder sb = new StringBuilder();
        if (stats.written > 0) {
            sb.append("已同步 ").append(stats.written).append(" 条新记录 · 设备 ").append(model);
        } else if (stats.failed > 0) {
            sb.append("⚠ 入队失败 ").append(stats.failed).append(" 条 · ")
                    .append(stats.firstError == null ? "校验不通过" : stats.firstError);
        } else if (stats.samples == 0) {
            sb.append("手环暂无分钟数据 · 设备 ").append(model)
                    .append(" · 请佩戴一段时间后等待同步");
        } else {
            sb.append("数据已是最新（").append(stats.duplicates).append(" 条重复）· 设备 ").append(model);
        }
        sb.append("\n样本 ").append(stats.samples).append(" 格 · 睡眠 ").append(stats.nights)
                .append(" 晚 · 待写入 ").append(safeCount(store)).append(" 条");
        long last = session.lastDataAt();
        if (last > 0) {
            sb.append(" · 最近数据 ").append((System.currentTimeMillis() - last) / 60_000L).append(" 分钟前");
        }
        String stage = session.stage();
        String err = session.lastError();
        if (err != null && !err.isEmpty()) sb.append("\n链路：").append(stage).append(" / ").append(err);
        return sb.toString();
    }

    private static int safeCount(HealthRecordStore store) {
        try { return store.count(); } catch (Throwable ignored) { return -1; }
    }

    private static void publishDeviceCard(Context context, String deviceId, String mac, BandSession session) {
        try {
            LocalPrefs state = LocalPrefs.open(context, "band-state");
            String model = session.model().isEmpty() ? "华为手环" : session.model();
            LocalPrefs.Editor editor = state.edit()
                    .putBoolean("registered", true)
                    .putString("deviceId", deviceId)
                    .putString("mac", mac)
                    .putString("name", model)
                    // OPPO Health hook expects this fixed model id for the band card / archive ownership.
                    .putString("modelId", "OB19B1")
                    .putString("firmware", "")
                    .putString("hardware", "")
                    .putBoolean("connected", session.isReady())
                    .putBoolean("charging", false)
                    .putLong("registeredAtMs", System.currentTimeMillis())
                    .putLong("lastUpdateMs", System.currentTimeMillis());
            int battery = session.battery();
            if (battery >= 0 && battery <= 100) editor.putInt("battery", battery);
            editor.commit();
        } catch (Throwable ignored) {
            Log.w(TAG, "device card publish failed", ignored);
        }
    }

    private static void syncSleep(Context context, HealthRecordStore store, String deviceId,
            BandSession session, Stats stats) {
        try {
            long now = System.currentTimeMillis();
            JSONArray nights = session.truSleep().query(now - 70L * DAY_MS, now).optJSONArray("nights");
            if (nights == null) return;
            stats.nights = nights.length();
            ZoneId zone = ZoneId.systemDefault();
            String zoneId = zone.getId();
            for (int i = 0; i < nights.length(); i++) {
                JSONObject night = nights.getJSONObject(i);
                long fall = night.optLong("fall");
                long wake = night.optLong("wake");
                if (fall <= 0 || wake <= fall) continue;
                JSONArray runs = night.optJSONArray("runs");
                if (runs == null) continue;
                for (int r = 0; r < runs.length(); r++) {
                    JSONArray run = runs.getJSONArray(r);
                    long start = run.optLong(0);
                    int minutes = run.optInt(1);
                    int huaweiStage = run.optInt(2);
                    if (start <= 0 || minutes <= 0) continue;
                    // bandcore uses 1 light / 2 REM / 3 deep / 4 awake (see LegacySleepNights).
                    int oppoStage = switch (huaweiStage) {
                        case 3 -> OHealthSleepPlan.DEEP;
                        case 2 -> OHealthSleepPlan.REM;
                        case 1 -> OHealthSleepPlan.LIGHT;
                        case 4 -> OHealthSleepPlan.AWAKE;
                        default -> OHealthSleepPlan.UNSTAGED;
                    };
                    for (int minute = 0; minute < minutes; minute++) {
                        long at = start + minute * MINUTE_MS;
                        enqueue(store, deviceId, "sleep_stage", at, at + MINUTE_MS,
                                null, "sleep", zoneId, false, oppoStage, stats);
                    }
                }
                enqueue(store, deviceId, "sleep_interval", fall, wake,
                        wake - fall, "sleep", zoneId, true, null, stats);
            }
        } catch (Throwable failure) {
            Log.w(TAG, "sleep sync failed", failure);
            if (stats.firstError == null) stats.firstError = "睡眠：" + failure.getClass().getSimpleName();
        }
    }

    private static boolean enqueue(HealthRecordStore store, String deviceId, String kind,
            long start, long end, Number value, String mode, String zone, boolean complete,
            Integer stage, Stats stats) {
        String recordId = deviceId + ":" + kind + ":" + start + ":" + mode
                + (stage == null ? "" : ":" + stage);
        try {
            JSONObject item = new JSONObject();
            item.put("recordId", recordId);
            item.put("deviceId", deviceId);
            item.put("kind", kind);
            item.put("startMs", start);
            item.put("endMs", end);
            item.put("value", value == null ? JSONObject.NULL : value);
            item.put("stage", stage == null ? JSONObject.NULL : stage);
            item.put("timezone", zone);
            item.put("sourceFingerprint", fingerprint(deviceId, kind, start, end, value, mode, stage));
            item.put("measurementMode", mode);
            item.put("complete", complete);
            Measurement measurement = Measurement.fromJson(item);
            HealthRecordStore.EnqueueResult result = store.enqueueMeasurement(measurement);
            if (result.added()) {
                stats.written++;
                return true;
            }
            stats.duplicates++;
            return false;
        } catch (Throwable failure) {
            stats.failed++;
            if (stats.firstError == null) {
                stats.firstError = kind + ": " + failure.getClass().getSimpleName()
                        + (failure.getMessage() == null ? "" : " " + failure.getMessage());
            }
            Log.w(TAG, "enqueue failed kind=" + kind + " start=" + start + ": " + failure);
            return false;
        }
    }

    /**
     * {@code Measurement} demands exactly 64 lowercase hex characters. Hand-rolled hex keeps
     * this working on older Android versions where {@code java.util.HexFormat} is unavailable.
     */
    private static String fingerprint(String deviceId, String kind, long start, long end,
            Number value, String mode, Integer stage) {
        String raw = deviceId + "|" + kind + "|" + start + "|" + end + "|"
                + (value == null ? "" : value) + "|" + mode + "|" + (stage == null ? "" : stage);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8));
            char[] out = new char[64];
            final char[] hex = "0123456789abcdef".toCharArray();
            for (int i = 0; i < 32; i++) {
                int b = digest[i] & 0xFF;
                out[i * 2] = hex[b >>> 4];
                out[i * 2 + 1] = hex[b & 0x0F];
            }
            return new String(out);
        } catch (Throwable impossible) {
            throw new IllegalStateException("FINGERPRINT_UNAVAILABLE", impossible);
        }
    }

    private static long dayStart(long ms) {
        return Instant.ofEpochMilli(ms).atZone(ZoneOffset.systemDefault()).toLocalDate()
                .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private static int daySlot(long ms) {
        long[] recent = new long[4];
        long today = dayStart(System.currentTimeMillis());
        for (int i = 0; i < 4; i++) recent[i] = today - (3L - i) * DAY_MS;
        long start = dayStart(ms);
        for (int i = 0; i < 4; i++) if (recent[i] == start) return i;
        return -1;
    }
}
