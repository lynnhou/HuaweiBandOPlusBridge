package io.github.lynnhou.bridge;

import android.content.Context;
import android.util.Log;

import io.github.bandbridge.core.BandSession;
import io.github.bandbridge.core.data.WorkoutSync;
import io.github.lynnhou.bridge.oppo.data.BandCatalog;
import io.github.lynnhou.bridge.oppo.data.DeviceImageStore;
import io.github.lynnhou.bridge.oppo.data.HealthRecordStore;
import io.github.lynnhou.bridge.oppo.data.LocalPrefs;
import io.github.lynnhou.bridge.oppo.hook.OHealthSleepPlan;
import io.github.lynnhou.bridge.oppo.integration.HealthQueueProvider;
import io.github.lynnhou.bridge.oppo.protocol.BandHistoryParser.Measurement;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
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
    /**
     * BandSession 现在每 30 s 轮询一次（目的是链路保活），但写库仍按 ~60 s 节流：
     * 每轮都遍历 3 天分钟数据、重复尝试入队会白白耗电。数据延迟反而从 60 s 降到 ~45 s。
     */
    private static final long SYNC_MIN_GAP_MS = 45_000L;

    private HealthBridge() {}

    /** One sync round, kept visible in the UI so a broken data plane is never silent again. */
    private static final class Stats {
        int samples, nights, written, duplicates, failed, workouts;
        String firstError;
    }

    public static void sync(Context context, BandSession session) {
        long nowWall = System.currentTimeMillis();
        if (nowWall - BridgePrefs.lastSyncAt(context) < SYNC_MIN_GAP_MS) return;
        BridgePrefs.setLastSyncAt(context, nowWall);
        try { SleepAutomation.checkRestore(context); } catch (Throwable ignored) { }   // 醒来后恢复免打扰
        Stats stats = new Stats();
        // 12-24：开关状态每 60 s 记一条——夜里若再被外部改写，明早导出能精确定位时刻
        logSwitchState(context);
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
                // Daytime minute SpO2 only in all-day mode (2); sleep mode (1) writes night SpO2 only.
                boolean allDaySpo2 = BridgePrefs.spo2Mode(context) == 2;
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
                    if (allDaySpo2 && oxygen >= 60 && oxygen <= 100) {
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
            // Minute-level night SpO2 (secondary source when the TruSleep summary lacks SpO2):
            // minutes inside last night's fall→wake window, written as night spo2 records.
            if (BridgePrefs.spo2Mode(context) != 0) {
                enqueueNightMinuteSpo2(context, store, deviceId, session, stats);
            }
            syncStress(context, store, deviceId, session, stats);
            syncWorkouts(context, store, deviceId, session, session.workoutSummaries(), samples, stats);

            if (stats.written > 0) notifyHook(context);
            String friendly = friendlyModel(session);
            String headline = renderHeadline(stats);
            BridgePrefs.setMetrics(context, friendly, stats.written, stats.duplicates,
                    stats.failed, stats.samples, stats.nights, safeCount(store),
                    session.lastDataAt(), session.stage(), session.lastError(), headline);
            BridgePrefs.setStatus(context, headline);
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

    /** Short, human-readable headline; the numeric detail lives in structured metrics. */
    private static String renderHeadline(Stats stats) {
        if (stats.written > 0) return "已同步 " + stats.written + " 条新记录";
        if (stats.failed > 0) return "入队失败 " + stats.failed + " 条"
                + (stats.firstError == null ? "" : " · " + stats.firstError);
        if (stats.samples == 0) return "手环暂无分钟数据 · 请佩戴一段时间后等待同步";
        return "数据已是最新（" + stats.duplicates + " 条重复）";
    }

    /** Chinese retail name for the connected Huawei wearable (never an opaque code). */
    private static String friendlyModel(BandSession session) {
        String raw = session.model();
        if (raw == null || raw.isEmpty()) return "华为穿戴设备";
        return BandCatalog.displayName(raw, raw);
    }

    private static int safeCount(HealthRecordStore store) {
        try { return store.count(); } catch (Throwable ignored) { return -1; }
    }

    static void publishDeviceCard(Context context, String deviceId, String mac, BandSession session) {
        try {
            LocalPrefs state = LocalPrefs.open(context, "band-state");
            String raw = session.model();
            String friendly = (raw == null || raw.isEmpty())
                    ? "华为穿戴设备" : BandCatalog.displayName(raw, raw);
            LocalPrefs.Editor editor = state.edit()
                    .putBoolean("registered", true)
                    .putString("deviceId", deviceId)
                    .putString("mac", mac)
                    // Chinese retail name: OPPO Health shows this instead of "Kimi-B29FB".
                    .putString("name", friendly)
                    .putString("rawModel", raw == null ? "" : raw)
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
            // Publish the bundled Huawei device picture (offline, no Xiaomi download).
            DeviceImageStore.requestRefresh(context);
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
            // 血氧模式：0 关闭（不写睡眠血氧）；1 睡眠自动监测；2 全天连续（睡眠血氧照写）
            int spo2Mode = BridgePrefs.spo2Mode(context);
            for (int i = 0; i < nights.length(); i++) {
                JSONObject night = nights.getJSONObject(i);
                long fall = night.optLong("fall");
                long wake = night.optLong("wake");
                if (fall <= 0 || wake <= fall) continue;
                // 睡眠血氧：TruSleep 摘要的血氧均值，夜间窗口一条 "spo2" 记录，
                // OHealthSleepWriter 会汇总写入 OPPO 睡眠索引（mode 1/2 时）
                if (spo2Mode != 0) {
                    int avgSpo = night.optInt("avgSpo", -1);
                    Log.i(TAG, "睡眠血氧 mode=" + spo2Mode + " avgSpo=" + avgSpo + " fall=" + fall + " wake=" + wake);
                    // 1.4.3-evidence：这条进时间线，明早导出就能直接看到手环昨晚到底有没有血氧值
                    // （avgSpo=-1 = 0x24 没开 / 没测到；>=60 = 有数据）。只打最近 3 晚，历史 18 晚全打会刷爆日志。
                    if (i >= nights.length() - 3) {
                        SyncLog.append(context, "sleep", "睡眠血氧 mode=" + spo2Mode
                                + " avgSpo=" + avgSpo + " 窗=" + fall + "→" + wake);
                    }
                    if (avgSpo >= 60 && avgSpo <= 100) {
                        enqueue(store, deviceId, "spo2", fall, wake,
                                avgSpo, "sleep", zoneId, true, null, stats);
                    }
                }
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
                // 睡眠呼吸暂停：rdi（呼吸紊乱指数）一晚一条，OPPO 侧由 sleep 写入器
                // 尝试写入其睡眠索引的呼吸暂停字段；snore（打鼾频率）进诊断。
                int rdi = night.optInt("rdi", -1);
                if (rdi >= 0 && rdi <= 100) {
                    enqueue(store, deviceId, "sleep_apnea", fall, wake,
                            rdi, "sleep", zoneId, true, null, stats);
                    BridgePrefs.setSleepApnea(context, rdi,
                            night.optInt("snore", -1), wake);
                }
            }
            // 学到的睡眠窗口（模式 1 血氧按时段开关用）：最近一晚入睡-30min → 醒来+30min；
            // 没有历史时用默认窗（今晚 22:30 → 明早 07:30），一晚之后自动贴合真实作息。
            try {
                long fallSec = session.truSleep().lastFallSec();
                long wakeSec = session.truSleep().lastWakeSec();
                long winStart, winEnd;
                if (fallSec > 0 && wakeSec > fallSec) {
                    winStart = (fallSec - 1800L) * 1000L;
                    winEnd = (wakeSec + 1800L) * 1000L;
                } else {
                    java.time.ZonedDateTime nowDt = java.time.ZonedDateTime.now(ZoneId.systemDefault());
                    winStart = java.time.ZonedDateTime.of(nowDt.toLocalDate(), java.time.LocalTime.of(22, 30),
                            ZoneId.systemDefault()).toInstant().toEpochMilli();
                    winEnd = java.time.ZonedDateTime.of(nowDt.toLocalDate().plusDays(1), java.time.LocalTime.of(7, 30),
                            ZoneId.systemDefault()).toInstant().toEpochMilli();
                }
                // The learned window is LAST night's. If it has already passed (morning sync),
                // project it forward by 24 h so it covers the COMING night, not a missed one.
                if (winEnd < System.currentTimeMillis()) {
                    winStart += 24L * 3600_000L;
                    winEnd += 24L * 3600_000L;
                }
                BridgePrefs.setSpo2Window(context, winStart, winEnd);
                // 1.4.3-spo2win：会话只在连接时读一次窗口；夜间保活让会话一连就是好几天，
                // 不推进去的话调度器整晚拿着旧窗口判定「窗外」，0x24 一次都不发（这正是
                // 12-21 晚整夜 spo=0 且无一条 autoSpO2 日志的根因）。
                try { session.setSpo2Window(winStart, winEnd); } catch (Throwable ignored) { }
            } catch (Throwable ignored) { }
            try { SleepAutomation.onNights(context, nights); } catch (Throwable ignored) { }
        } catch (Throwable failure) {
            Log.w(TAG, "sleep sync failed", failure);
            if (stats.firstError == null) stats.firstError = "睡眠：" + failure.getClass().getSimpleName();
        }
    }

    /** 每 60 s 记一次四个健康开关 + 血氧模式（kind=switch）。夜里被外部改写时，明早导出
     *  按时间戳就能看出是哪一次同步后变的——这是抓「谁在夜里关开关」的关键证据。 */
    private static long lastSwitchLogAt;
    private static void logSwitchState(Context context) {
        long now = System.currentTimeMillis();
        if (now - lastSwitchLogAt < 60_000L) return;
        lastSwitchLogAt = now;
        try {
            SyncLog.append(context, "switch", "开关 压力=" + BridgePrefs.stressSwitch(context)
                    + " 传感器=" + BridgePrefs.healthSensors(context)
                    + " 清单=" + BridgePrefs.healthFeatures(context)
                    + " 心律失常=" + BridgePrefs.arrhythmiaSwitch(context)
                    + " 血氧模式=" + BridgePrefs.spo2Mode(context));
        } catch (Throwable ignored) { }
    }

    /** Minute-level night SpO2 from the band's minute archive (fall→wake window of the last
     *  night). Secondary source: works even when the TruSleep summary lacks SpO2, as long as
     *  the band filled minute spo while 0x24 was on.
     *  12-25 深度审查终极根因：SampleStore.query() 返回的 t 是「毫秒」，而 fallSec/wakeSec
     *  是「秒」。旧代码拿毫秒比秒（sec < fallSec 永远为假、sec >= wakeSec 永远为真）→ 整夜
     *  血氧一条都写不出去。这是从第一天就存在的单位 bug，不是窗口错位。修复：t 除以 1000
     *  转回秒再比。 */
    private static long lastNightSpoLogAt;
    private static void enqueueNightMinuteSpo2(Context context, HealthRecordStore store, String deviceId,
            BandSession session, Stats stats) {
        try {
            long fallSec = session.truSleep().lastFallSec();
            long wakeSec = session.truSleep().lastWakeSec();
            if (fallSec <= 0 || wakeSec <= fallSec) return;
            JSONObject win = session.samples().query(fallSec - 120L, wakeSec + 120L);
            JSONArray t = win.optJSONArray("t");
            JSONArray spo = win.optJSONArray("spo");
            if (t == null || spo == null) return;
            String zone = ZoneId.systemDefault().getId();
            int kept = 0, inWindow = 0;
            for (int i = 0; i < t.length(); i++) {
                long sec = t.optLong(i) / 1000L;   // query 返回毫秒 → 转回秒，与 fallSec/wakeSec 同单位
                if (sec < fallSec || sec >= wakeSec) continue;
                inWindow++;
                int v = spo.optInt(i);
                if (v < 60 || v > 100) continue;
                long at = sec * 1000L;
                if (enqueue(store, deviceId, "spo2", at, at + MINUTE_MS,
                        v, "sleep", zone, true, null, stats)) kept++;
            }
            long now = System.currentTimeMillis();
            if (now - lastNightSpoLogAt > 10 * 60_000L) {
                lastNightSpoLogAt = now;
                SyncLog.append(context, "sleep", "夜间分钟血氧 窗=" + fallSec + "→" + wakeSec
                        + " 窗内样本=" + inWindow + " 写入=" + kept);
            }
        } catch (Throwable failure) {
            Log.w(TAG, "minute SpO2 sync failed", failure);
        }
    }

    /**
     * 手环自测压力（rrisqi_data.bin → StressSync.download → session.stress()）→ OPPO 健康压力页。
     *
     * <p>bandcore 一直在采集压力并写进 {@code DictStore("stress")}，但旧版 HealthBridge
     * 从未读过它，所以 OPPO 健康里始终没有压力数据。OPPO 侧 {@code HealthRecord} /
     * {@code HealthRecordStore} / {@code OHealthHealthModels.STRESS}(表 1017) /
     * {@code OHealthHealthImportHook} 早已完整支持 {@code stress}。</p>
     *
     * <p>格式：{@code query()} 返回 {@code {"recs":[{start,end,v:{score,level}},...]}}，
     * start/end 为毫秒。OPPO 约束很严：stress 必须是「恰好 60000 ms 的 continuous 窗口」、
     * value 为 1..100 的整数、stage=null、complete=false。手环给的是长度不定的区间，
     * 因此按 start 所在整分钟对齐成标准分钟窗口；同一分钟多条取最后一条（最新自测），
     * recordId 稳定 ⇒ 重复轮询幂等。</p>
     */
    private static void syncStress(Context context, HealthRecordStore store, String deviceId,
            BandSession session, Stats stats) {
        try {
            long now = System.currentTimeMillis();
            JSONArray recs = session.stress().query(now - LOOKBACK_MS, now + MINUTE_MS)
                    .optJSONArray("recs");
            if (recs == null) { BridgePrefs.setStress(context, 0); return; }
            String zone = ZoneId.systemDefault().getId();
            java.util.LinkedHashMap<Long, Integer> byMinute = new java.util.LinkedHashMap<>();
            for (int i = 0; i < recs.length(); i++) {
                JSONObject rec = recs.optJSONObject(i);
                if (rec == null) continue;
                long start = rec.optLong("start");
                if (start <= 0) continue;
                JSONObject v = rec.optJSONObject("v");
                int score = v == null ? 0 : v.optInt("score", 0);
                if (score < 1 || score > 100) continue;   // 0 = 空档，不是读数
                long minute = (start / MINUTE_MS) * MINUTE_MS;
                byMinute.put(minute, score);               // 后到的覆盖同一分钟
            }
            int kept = 0;
            for (java.util.Map.Entry<Long, Integer> e : byMinute.entrySet()) {
                long minute = e.getKey();
                if (enqueue(store, deviceId, "stress", minute, minute + MINUTE_MS,
                        e.getValue(), "continuous", zone, false, null, stats)) kept++;
            }
            // Cumulative: once written, later rounds add 0 — the count must not regress
            // or the diagnostics row would flip back to "no readings" after the first sync.
            BridgePrefs.setStress(context, BridgePrefs.stress(context) + kept);
        } catch (Throwable failure) {
            Log.w(TAG, "stress sync failed", failure);
            if (stats.firstError == null) stats.firstError = "压力：" + failure.getClass().getSimpleName();
        }
    }

    /**
     * Turn sustained step / heart-rate windows into OPPO sport rows.
     *
     * <p>The Huawei workout-file protocol is not implemented in bandcore, so this is a
     * documented fallback derived from real minute data (see {@link WorkoutDetector}).
     * The resulting {@code sport_session} records are consumed by {@code OHealthSportWriter}
     * and written into OPPO Health's {@code DBOneTimeSport} table (1004), which is what the
     * "运动" page and third-party step rankings read.</p>
     */
    /**
     * Sport rows for OPPO Health (table 1004).
     *
     * <p>First choice: the band's own workout summaries (service 17/08) — real sport type
     * (hiking = 506), real duration, real kcal / distance / steps. Fallback: sustained
     * step windows derived from minute data (see {@link WorkoutDetector}) for bands that
     * do not answer service 17.</p>
     */
    private static void syncWorkouts(Context context, HealthRecordStore store, String deviceId,
            BandSession session, List<WorkoutSync.Summary> real, JSONObject samples, Stats stats) {
        try {
            String zone = ZoneId.systemDefault().getId();
            // ① real band workouts: correct type + real duration
            for (WorkoutSync.Summary w : real) {
                Integer mode = SportTypeMapping.oppoMode(w.type);
                if (mode == null) continue;                 // OPPO has no matching type: skip honestly
                long startMs = w.startSec * 1000L;
                long endMs = w.endSec * 1000L;
                if (endMs <= startMs) continue;
                String recordId = deviceId + ":sport_session:band:" + startMs;
                String fp = fingerprint(deviceId, "sport_session", startMs, endMs,
                        w.steps, mode + ":" + w.totalSec, null);
                JSONObject item = new JSONObject();
                try {
                    item.put("recordId", recordId);
                    item.put("deviceId", deviceId);
                    item.put("kind", "sport_session");
                    item.put("startMs", startMs);
                    item.put("endMs", endMs);
                    item.put("value", mode);
                    item.put("stage", JSONObject.NULL);
                    item.put("timezone", zone);
                    item.put("sourceFingerprint", fp);
                    item.put("measurementMode", "continuous");
                    item.put("complete", true);
                    item.put("calories", w.calories >= 0 ? w.calories : JSONObject.NULL);
                    item.put("distance", w.distance >= 0 ? w.distance : JSONObject.NULL);
                    item.put("reps", w.steps >= 0 ? w.steps : JSONObject.NULL);
                    item.put("duration", w.totalSec > 0 ? w.totalSec : (int) ((endMs - startMs) / 1000L));
                } catch (Exception impossible) {
                    continue;
                }
                Measurement measurement = Measurement.fromJson(item);
                HealthRecordStore.EnqueueResult result = store.enqueueMeasurement(measurement);
                if (result.added()) {
                    stats.written++;
                    stats.workouts++;
                } else {
                    stats.duplicates++;
                }
            }
            // ② fallback: step-window derivation when the band keeps no workout records
            if (real.isEmpty()) {
                for (WorkoutDetector.Session w : WorkoutDetector.detect(samples, System.currentTimeMillis())) {
                    String recordId = deviceId + ":sport_session:" + w.startMs + ":continuous";
                    String fp = fingerprint(deviceId, "sport_session", w.startMs, w.endMs,
                            w.steps, w.mode + ":" + w.durationSec, null);
                    JSONObject item = w.toMeasurementJson(deviceId, zone, fp);
                    Measurement measurement = Measurement.fromJson(item);
                    HealthRecordStore.EnqueueResult result = store.enqueueMeasurement(measurement);
                    if (result.added()) {
                        stats.written++;
                        stats.workouts++;
                    } else {
                        stats.duplicates++;
                }
                }
            }
            // Cumulative like stress: later rounds add 0, the count must not regress.
            BridgePrefs.setWorkouts(context, BridgePrefs.workouts(context) + stats.workouts);
        } catch (Throwable failure) {
            Log.w(TAG, "workout sync failed: " + failure);
            if (stats.firstError == null) stats.firstError = "运动：" + failure.getClass().getSimpleName();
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
