package io.github.huaweiband2oplus.bridge;

import android.content.Context;
import android.util.Log;

import io.github.bandbridge.core.BandSession;
import io.github.huaweiband2oplus.bridge.oppo.data.HealthRecordStore;
import io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs;
import io.github.huaweiband2oplus.bridge.oppo.hook.OHealthSleepPlan;
import io.github.huaweiband2oplus.bridge.oppo.protocol.BandHistoryParser.Measurement;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Locale;

/**
 * Converts bandcore's minute archive into the normalised measurement queue consumed by the
 * OPPO Health hook. Nothing here talks to the network: the hook process reads the same local
 * SQLite queue through {@code HealthQueueProvider}.
 */
public final class HealthBridge {
    private static final String TAG = "HuaweiOplusBridge";
    private static final long DAY_MS = 86_400_000L;
    private static final long MINUTE_MS = 60_000L;
    private static final long LOOKBACK_MS = 3L * DAY_MS;

    private HealthBridge() {}

    public static void sync(Context context, BandSession session) {
        try {
            String deviceId = BridgePrefs.deviceId(context);
            String mac = BridgePrefs.mac(context);
            publishDeviceCard(context, deviceId, mac, session);

            HealthRecordStore store = BridgeApplication.store(context);
            // The hook adopts the real OPPO account as soon as com.heytap.health starts.
            // Before that happens there is no valid write target, so retry on the next round.
            if (!"ACCOUNT_CONFIRMED".equals(store.accountState())) {
                BridgePrefs.setStatus(context, "等待 OPPO 健康账户确认");
                return;
            }

            long now = System.currentTimeMillis();
            long fromSec = (now - LOOKBACK_MS) / 1000L;
            long toSec = (now + MINUTE_MS) / 1000L;
            JSONObject samples = session.samples().query(fromSec, toSec);
            int written = 0;
            JSONArray t = samples.optJSONArray("t");
            JSONArray hr = samples.optJSONArray("hr");
            JSONArray spo = samples.optJSONArray("spo");
            JSONArray steps = samples.optJSONArray("steps");
            JSONArray rhr = samples.optJSONArray("rhr");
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
                        written += enqueue(store, deviceId, "steps_interval", start, start + MINUTE_MS,
                                step, "continuous", zone, false, null) ? 1 : 0;
                    }
                    int heart = hr.optInt(i);
                    if (heart >= 40 && heart <= 220) {
                        written += enqueue(store, deviceId, "heart_rate", start, start + MINUTE_MS,
                                heart, "continuous", zone, false, null) ? 1 : 0;
                    }
                    int oxygen = spo.optInt(i);
                    if (oxygen >= 60 && oxygen <= 100) {
                        written += enqueue(store, deviceId, "spo2", start, start + MINUTE_MS,
                                oxygen, "continuous", zone, false, null) ? 1 : 0;
                    }
                }
                for (int s = 0; s < daySteps.length; s++) {
                    if (daySteps[s] > 0) {
                        long start = dayStart[s];
                        written += enqueue(store, deviceId, "steps_day", start, start + DAY_MS,
                                daySteps[s], "continuous", zone, false, null) ? 1 : 0;
                    }
                }
                for (int i = 0; i < rhr.length(); i++) {
                    int rest = rhr.optInt(i);
                    if (rest < 40 || rest > 220) continue;
                    long at = t.optLong(i) + 12L * 3_600_000L;
                    written += enqueue(store, deviceId, "heart_rate", at, at + 1,
                            rest, "resting", zone, false, null) ? 1 : 0;
                }
            }
            written += syncSleep(context, store, deviceId, session);
            BridgePrefs.setStatus(context, String.format(Locale.ROOT,
                    "已同步 %d 条新记录 · 设备 %s", written, session.model().isEmpty() ? "华为手环" : session.model()));
            Log.i(TAG, "health sync queued=" + written);
        } catch (Throwable failure) {
            Log.w(TAG, "health sync failed: " + failure, failure);
            BridgePrefs.setStatus(context, "同步失败：" + failure.getClass().getSimpleName());
        }
    }

    private static void publishDeviceCard(Context context, String deviceId, String mac, BandSession session) {
        try {
            LocalPrefs state = LocalPrefs.open(context, "band-state");
            LocalPrefs.Editor editor = state.edit()
                    .putBoolean("registered", true)
                    .putString("deviceId", deviceId)
                    .putString("mac", mac)
                    .putString("name", session.model().isEmpty() ? "华为手环" : session.model())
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

    private static int syncSleep(Context context, HealthRecordStore store, String deviceId, BandSession session) {
        int added = 0;
        try {
            long now = System.currentTimeMillis();
            JSONArray nights = session.truSleep().query(now - 70L * DAY_MS, now).optJSONArray("nights");
            if (nights == null) return 0;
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
                    int oppoStage = switch (huaweiStage) {
                        case 3 -> OHealthSleepPlan.DEEP;
                        case 2 -> OHealthSleepPlan.REM;
                        case 1 -> OHealthSleepPlan.LIGHT;
                        case 4 -> OHealthSleepPlan.AWAKE;
                        default -> OHealthSleepPlan.UNSTAGED;
                    };
                    for (int minute = 0; minute < minutes; minute++) {
                        long at = start + minute * MINUTE_MS;
                        if (enqueue(store, deviceId, "sleep_stage", at, at + MINUTE_MS,
                                null, "sleep", zoneId, false, oppoStage)) added++;
                    }
                }
                if (enqueue(store, deviceId, "sleep_interval", fall, wake,
                        wake - fall, "sleep", zoneId, true, null)) added++;
            }
        } catch (Throwable failure) {
            Log.w(TAG, "sleep sync failed", failure);
        }
        return added;
    }

    private static boolean enqueue(HealthRecordStore store, String deviceId, String kind,
            long start, long end, Number value, String mode, String zone, boolean complete, Integer stage) {
        try {
            JSONObject item = new JSONObject();
            item.put("recordId", deviceId + ":" + kind + ":" + start + ":" + mode
                    + (stage == null ? "" : ":" + stage));
            item.put("deviceId", deviceId);
            item.put("kind", kind);
            item.put("startMs", start);
            item.put("endMs", end);
            item.put("value", value == null ? JSONObject.NULL : value);
            item.put("stage", stage == null ? JSONObject.NULL : stage);
            item.put("timezone", zone);
            item.put("sourceFingerprint", "huawei-band-" + kind + "-" + start);
            item.put("measurementMode", mode);
            item.put("complete", complete);
            Measurement measurement = Measurement.fromJson(item);
            store.enqueueMeasurement(measurement);
            return true;
        } catch (Throwable ignored) {
            return false;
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
