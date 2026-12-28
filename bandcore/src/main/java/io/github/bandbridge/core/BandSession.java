package io.github.bandbridge.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import io.github.bandbridge.core.auth.AuthFlow;
import io.github.bandbridge.core.data.DeviceInit;
import io.github.bandbridge.core.data.DictStore;
import io.github.bandbridge.core.data.DictSync;
import io.github.bandbridge.core.data.FeatureUpload;
import io.github.bandbridge.core.data.HrLiveSession;
import io.github.bandbridge.core.data.SampleStore;
import io.github.bandbridge.core.data.SleepSync;
import io.github.bandbridge.core.data.StepSync;
import io.github.bandbridge.core.data.StressSync;
import io.github.bandbridge.core.data.TruSleepStore;
import io.github.bandbridge.core.data.TruSleepSync;
import io.github.bandbridge.core.data.WorkoutSync;
import io.github.bandbridge.core.data.WeatherSync;
import io.github.bandbridge.core.proto.HuaweiPacket;
import io.github.bandbridge.core.proto.HuaweiStressParser;
import io.github.bandbridge.core.proto.HuaweiTLV;
import io.github.bandbridge.core.proto.LegacySleepNights;
import io.github.bandbridge.core.proto.packets.Alarms;
import io.github.bandbridge.core.proto.packets.DataSync;
import io.github.bandbridge.core.proto.packets.DeviceConfig;
import io.github.bandbridge.core.proto.packets.FitnessData;
import io.github.bandbridge.core.proto.packets.FindPhone;
import io.github.bandbridge.core.proto.packets.HuaweiDataSyncCommon;
import io.github.bandbridge.core.proto.packets.MusicControl;
import io.github.bandbridge.core.proto.packets.Stress;
import io.github.bandbridge.core.proto.packets.Notifications;
import io.github.bandbridge.core.proto.packets.FileUpload;
import io.github.bandbridge.core.proto.packets.Watchface;
import io.github.bandbridge.core.transport.HuaweiLink;
import io.github.bandbridge.core.transport.PacketAssembler;
import io.github.bandbridge.core.transport.RequestRunner;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * One connection to one Huawei band: scan → BLE link → HiChain auth → device init → sync loop,
 * plus answering what the band asks the phone for (phone info, weather, music, feature list).
 *
 * <p>Data is kept on the phone in small JSON stores (see {@link #samples()}, {@link #truSleep()},
 * {@link #stress()}, {@link #emotion()}). Nothing here touches the network; weather comes from
 * the app through {@link Hooks#weather()}.</p>
 *
 * <p>Threading: BLE callbacks only feed bytes in; a single worker thread runs auth, init and the
 * sync loop (one minute per round). Public methods are safe to call from any thread.</p>
 *
 * <p>Verified on a HUAWEI Band 10. The band must NOT be paired with the Huawei Health app at the
 * same time (unpair / factory-reset it first).</p>
 */
public final class BandSession {

    /** Things that differ per app. Every method may return null / do nothing. */
    public interface Hooks {
        /** Weather to push to the band (format: see {@link WeatherSync}), or null if you have none yet. */
        default JSONObject weather() { return null; }
        /** Called when the band wants weather and there is none (or it is older than 50 min). */
        default void weatherNeeded() { }
        /** Now playing on the phone: {title, artist, playing}. Null = nothing playing. */
        default JSONObject nowPlaying() { return null; }
        /** Band music page button: 1 play, 2 pause, 3 previous, 4 next, 5 volume up, 6 volume down. */
        default void musicButton(int button) { }
        /** User profile for calories / stress; null = not filled in. */
        default DeviceInit.Profile profile() { return null; }
        /** State changed ("scanning", "auth", "ready", "lost", "authfail", "off"). */
        default void onState(String state) { }
        /** A sync round finished and stored new data. */
        default void onData(int newSamples) { }
        /** Stress calibration progress: state "measuring" (left, beats) / "done" (score) / "fail". */
        default void onCalibration(String state, int a, int b) { }
        /** Band pressed "find phone" — ring / vibrate the handset until it is stopped. */
        default void onFindPhone(boolean start) { }
        /** Band pushed its battery level asynchronously (service 0x01/0x27). */
        default void onBandBattery(int level) { }

        /**
         * 手环端用户划掉了一条通知（service 0x02 / command 0x06）：手机也要停掉对应的系统通知。
         * app / key / id / channel / category 与 {@link #sendNotification} 下发时一致。
         */
        default void onNotificationDismissed(String app, String key, int id, String channel, String category) { }

        /**
         * 心跳直播（0x19 逐拍流）：测量期间每个包刷新一次，结束后 running=false
         * （endReason 说明是到点 / 被停 / 没数据 / 出错）。
         */
        default void onHrLive(HrLiveSession.Snapshot snapshot) { }
        /** 表盘安装结果：0=进行中 1=成功 2=手环不支持 3=失败 4=被删除（签名校验）。 */
        default void onWatchfaceResult(int code, String detail) { }
    }

    public static final int PHASE_IDLE = 0, PHASE_SCAN = 1, PHASE_AUTH = 2, PHASE_READY = 3;

    /**
     * 同步循环的最大空闲时间。原来整整等 1 分钟（kick.poll(1, MINUTES)）——这段时间
     * FE01/FE02 上没有任何华为私有协议包往返，部分华为手环固件（Band 9/10）会把这判成
     * 「手机不再管我」而主动断开省电，于是每隔一分钟就掉一次线、再重连一次，
     * 表现就是「总是自动断开、不能持久连接」。压到 30 秒，链路持续有真实数据请求往返。
     * 上层 HealthBridge 自己有节流，不会因为轮询变快而多写数据。
     */
    private static final long SYNC_IDLE_MS = 30_000L;
    /** 手环长时间离开后，别等 5 分钟才再找一次。 */
    private static final long GIVEUP_RETRY_MS = 90_000L;

    private static final String PAIR_SP = "bandbridge_pair";
    private static final int[] DICT_CLASSES = { DictSync.EMOTION };   // HRV 500044 / skin temp 400012: not on Band 10

    private final Context app;
    private final Hooks hooks;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final LinkedBlockingQueue<Boolean> kick = new LinkedBlockingQueue<>();

    private volatile boolean want = false;
    private volatile int phase = PHASE_IDLE;
    private volatile int gen = 0;
    private volatile String lastErr = "", lastStage = "";
    private volatile HuaweiLink link;
    private volatile AuthFlow auth;
    private volatile PacketAssembler assembler;
    private volatile RequestRunner runner;
    private volatile DeviceInit deviceInit;
    /** The band's own workout summaries (service 17), refreshed every 30 min; consumed by the app. */
    private volatile List<WorkoutSync.Summary> workoutSummaries = java.util.Collections.emptyList();
    private volatile Thread worker;

    private final SampleStore samples;
    private final TruSleepStore truSleep;
    private final DictStore stress, emotion, apnea;

    /* per-connection flags */
    private volatile boolean profileDirty, autoStressSent, stressSwitchOff, featWanted, featDone, wxWanted, wxAckOnly, dictKick, wantCalib, calibRunning;
    private volatile int featTries, round;
    /* 脉搏波心律失常分析：手环端应用/自动检测/提醒三个开关（GB HuaweiDataSyncArrhythmia） */
    private volatile boolean arrhythmiaWanted, arrhythmiaSent, arrhythmiaOn = true;
    private volatile int arrhythmiaTries;
    /* 睡眠呼吸暂停筛查：手环端筛查/呼吸监测两个开关（GB HuaweiDataSyncSleepApnea） */
    private volatile boolean apneaWanted, apneaSent, apneaOn = true;
    private volatile int apneaTries;
    private volatile long lastTruAt, lastStressAt, lastDictAt, wxSentAt, lastDataAt, lastWorkoutAt;
    private volatile String lastMusicSig = "";

    /* 心跳直播（0x19 逐拍流）：请求 → 同步循环里跑一轮 → 结果留在 hrLiveSnap（结束后也留着） */
    private volatile int wantHrLiveSec;
    private volatile HrLiveSession hrLiveSess;
    private volatile HrLiveSession.Callback hrLiveCallback;
    private volatile HrLiveSession.Snapshot hrLiveSnap;

    /* 表盘安装（0x27/0x28）：用户选本地 .hwt → 同步循环里跑一轮安装握手 */
    private volatile String watchFaceJobFile;
    private volatile byte[] watchFaceJobData;
    /** 安装结果回调（UI 用）：0=进行中 1=成功 2=手环不支持 3=上传失败 4=被手环删除（签名校验） */
    public interface WatchFaceCallback { void onResult(int code, String detail); }
    private volatile WatchFaceCallback watchFaceCallback;

    public BandSession(Context context, Hooks hooks) {
        this.app = context.getApplicationContext();
        this.hooks = hooks == null ? new Hooks() { } : hooks;
        this.samples = new SampleStore(app);
        this.truSleep = new TruSleepStore(app);
        this.stress = new DictStore(app, "stress");
        this.emotion = new DictStore(app, DictSync.EMOTION);
        this.apnea = new DictStore(app, "apnea");
    }

    /* ── public API ─────────────────────────────────────────────────────────── */

    public SampleStore samples() { return samples; }
    public TruSleepStore truSleep() { return truSleep; }
    public DictStore stress() { return stress; }
    public DictStore emotion() { return emotion; }
    /** 手环自测的睡眠呼吸暂停筛查结果（字典类 500002；夜间风险等级）。 */
    public DictStore apnea() { return apnea; }
    public int phase() { return phase; }
    public boolean isReady() { return phase == PHASE_READY; }
    /* System Bluetooth bond (see HuaweiLink.sysBond). Manual, user-initiated only. */
    public int sysBondState() { HuaweiLink l = link; return l == null ? -1 : l.sysBondState(); }
    public String sysBond() { HuaweiLink l = link; return (l == null || !isReady()) ? "notready" : l.sysBond(); }
    public String sysUnbond() { HuaweiLink l = link; return l == null ? "nolink" : l.sysUnbond(); }
    public String lastError() { return lastErr; }
    public String stage() { return lastStage; }
    public long lastDataAt() { return lastDataAt; }
    public int battery() { DeviceInit d = deviceInit; return d == null ? -1 : d.battery; }
    public String model() { DeviceInit d = deviceInit; return d == null ? "" : d.model; }

    /** The band's own workout summaries (real type / duration / kcal), refreshed every 30 min. */
    public List<WorkoutSync.Summary> workoutSummaries() { return workoutSummaries; }
    public HuaweiStressParser.StressData calibration() { return StressSync.loadCalib(app); }
    public boolean calibrating() { return calibRunning; }

    /** Start (or retry). Needs BLUETOOTH_SCAN / BLUETOOTH_CONNECT already granted. */
    public void start() {
        want = true;
        lastErr = "";
        h.post(() -> {
            if (phase == PHASE_READY && link != null) return;
            Thread w = worker;
            if (w != null && w.isAlive()) return;
            if (link != null && (link.hasGivenUp() || phase == PHASE_AUTH)) teardown();
            boot();
        });
    }

    public void stop() {
        want = false;
        h.post(() -> { h.removeCallbacks(giveupRetry); teardown(); state("off"); });
    }

    /** Pull now (otherwise it pulls once a minute). */
    public void syncNow() {
        // TruSleep is a file download (a few seconds); tapping sync again within 2 min reuses the last one
        if (System.currentTimeMillis() - lastTruAt > 120_000L) lastTruAt = 0;
        kick.offer(Boolean.TRUE);
    }

    /** New weather is available from {@link Hooks#weather()} → push it now. */
    public void weatherChanged() { wxSentAt = 0; kick.offer(Boolean.TRUE); }

    /** Profile changed → resend on the next round. */
    public void profileChanged() { profileDirty = true; kick.offer(Boolean.TRUE); }

    /** Phone playback changed → tell the band (deduplicated). */
    public void nowPlayingChanged() { sendMusicInfo(false); }

    /** Start a 60-second stress calibration (sit still). Progress via {@link Hooks#onCalibration}. */
    public boolean calibrateStress() {
        if (phase != PHASE_READY || calibRunning) return false;
        wantCalib = true;
        kick.offer(Boolean.TRUE);
        return true;
    }

    /* ── 闹钟互联（service 0x08）──────────────────────────────────────────── */

    /** Read the band's five event alarms and its smart alarm. Blocking: call off the UI thread. */
    public JSONObject readAlarms() {
        JSONObject out = new JSONObject();
        RequestRunner r = runner;
        if (phase != PHASE_READY || r == null) return null;
        try {
            JSONArray events = new JSONArray();
            HuaweiPacket p = r.call(new Alarms.EventAlarmsList.Request(r.params()), 3000, "eventAlarmList");
            if (p instanceof Alarms.EventAlarmsList.Response) {
                Alarms.EventAlarmsList.Response list = (Alarms.EventAlarmsList.Response) p;
                list.parseTlv();
                for (Alarms.EventAlarm a : list.eventAlarms) {
                    events.put(new JSONObject()
                            .put("slot", a.index & 0xFF)
                            .put("enabled", a.status)
                            .put("hour", a.startHour & 0xFF)
                            .put("minute", a.startMinute & 0xFF)
                            .put("repeat", a.repeat & 0xFF)
                            .put("name", a.name));
                }
            }
            out.put("events", events);
            try {
                HuaweiPacket sp = r.call(new Alarms.SmartAlarmList.Request(r.params()), 3000, "smartAlarmList");
                if (sp instanceof Alarms.SmartAlarmList.Response) {
                    Alarms.SmartAlarmList.Response sr = (Alarms.SmartAlarmList.Response) sp;
                    sr.parseTlv();
                    if (sr.smartAlarm != null) {
                        out.put("smart", new JSONObject()
                                .put("enabled", sr.smartAlarm.status)
                                .put("hour", sr.smartAlarm.startHour & 0xFF)
                                .put("minute", sr.smartAlarm.startMinute & 0xFF)
                                .put("repeat", sr.smartAlarm.repeat & 0xFF)
                                .put("aheadMinutes", sr.smartAlarm.aheadTime & 0xFF));
                    }
                }
            } catch (Throwable ignored) { /* smart alarm is optional */ }
            return out;
        } catch (Throwable t) {
            Probe.post("hwalarm", "read fail | " + t.getClass().getSimpleName());
            return null;
        }
    }

    /** Write all event alarms (empty array clears the band) and optionally the smart alarm. */
    public boolean writeAlarms(JSONArray events, JSONObject smart) {
        RequestRunner r = runner;
        if (phase != PHASE_READY || r == null) return false;
        try {
            Alarms.EventAlarmsRequest req = new Alarms.EventAlarmsRequest(r.params());
            for (int i = 0; events != null && i < events.length() && i < Alarms.EVENT_SLOTS; i++) {
                JSONObject e = events.optJSONObject(i);
                if (e == null) continue;
                req.addEventAlarm(new Alarms.EventAlarm(
                        (byte) e.optInt("slot", i + 1),
                        e.optBoolean("enabled"),
                        (byte) e.optInt("hour", 7),
                        (byte) e.optInt("minute", 0),
                        (byte) e.optInt("repeat", 0),
                        e.optString("name", "闹钟")));
            }
            r.sendOnly(req);
            if (smart != null) {
                r.sendOnly(new Alarms.SmartAlarmRequest(r.params(), new Alarms.SmartAlarm(
                        smart.optBoolean("enabled"),
                        (byte) smart.optInt("hour", 7),
                        (byte) smart.optInt("minute", 0),
                        (byte) smart.optInt("repeat", 0),
                        (byte) smart.optInt("aheadMinutes", 0))));
            }
            Probe.post("hwalarm", "write | n=" + (events == null ? 0 : events.length()));
            return true;
        } catch (Throwable t) {
            Probe.post("hwalarm", "write fail | " + t.getClass().getSimpleName());
            return false;
        }
    }

    /** Clear all event alarm slots to stop a ringing alarm. The caller must re-send
     *  the alarm list afterwards to restore future alarms. */
    public boolean clearAlarms() {
        RequestRunner r = runner;
        if (phase != PHASE_READY || r == null) return false;
        try {
            Alarms.EventAlarmsRequest req = new Alarms.EventAlarmsRequest(r.params());
            // Empty list → Gadgetbridge sends a bare index-1 entry → band clears all slots
            r.sendOnly(req);
            Probe.post("hwalarm", "clear | all event alarm slots cleared (stop ringing)");
            return true;
        } catch (Throwable t) {
            Probe.post("hwalarm", "clear fail | " + t.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Software-side "enable health research features", the way Huawei Health does on every
     * connect: a freshly reset / re-paired band leaves continuous HR, SpO2 and TruSleep OFF,
     * and it refuses to show the pressure / pulse-wave arrhythmia research entries until the
     * phone uploads its feature list.
     *
     * <p>Split into two independently toggleable halves so the UI can expose real switches:
     * {@link #enableHealthSensors(boolean)} sends FitnessData 0x07/0x17, 0x24, 0x16;
     * {@link #uploadHealthFeatures()} re-runs the 0x28 FeatureUpload handshake carrying
     * com.huawei.health.pwvdetection and com.huawei.watch.health.arrhythmia.</p>
     */
    public boolean enableHealthFeatures() {
        boolean sensors = enableHealthSensors(true);
        uploadHealthFeatures();
        return sensors;
    }

    /** Send the three FitnessData sensor switches Huawei Health re-applies on every connect.
     * SpO2 (0x24) on connect for BOTH mode 1 and 2 — the scheduler turns it off for mode 1
     * when outside the sleep window. This way a reconnect during the sleep window (even if
     * the app was killed and restarted mid-night) immediately enables SpO2. */
    public boolean enableHealthSensors(boolean enabled) {
        RequestRunner r = runner;
        if (phase != PHASE_READY || r == null) return false;
        try {
            HuaweiPacket.ParamsProvider pp = r.params();
            r.sendOnly(new FitnessData.EnableAutomaticHeartrate.Request(pp, enabled));
            boolean spo2On = enabled && spo2Mode != 0;
            r.sendOnly(new FitnessData.EnableAutomaticSpo.Request(pp, spo2On));
            if (spo2On) spo2SensorOn = true;   // scheduler knows it's on → can turn off outside window
            r.sendOnly(new FitnessData.TruSleep.Request(pp, enabled));
            Probe.post("hwhealth", "sensors | autoHR/truSleep "
                    + (enabled ? "on" : "off") + " autoSpO2 "
                    + (enabled && spo2Mode != 0 ? "on" : "off"));
            return true;
        } catch (Throwable t) {
            Probe.post("hwhealth", "sensor fail | " + t.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 血氧监测模式：0 = 关闭，1 = 睡眠自动监测（只按学到的睡眠时段测），2 = 全天连续监测。
     * 模式 1 由 applySpo2Schedule 在睡眠窗口内开关 0x24——白天不测、不耗电；
     * 模式 2 全天开 0x24。
     */
    private volatile int spo2Mode = 0;

    /** Learned sleep window (absolute ms): SpO2 sensor on from fall-30min to wake+30min. */
    private volatile long spo2WinStart, spo2WinEnd;
    /** Local mirror of the band's 0x24 state so the scheduler only sends transitions. */
    private volatile boolean spo2SensorOn;

    /** Update the session's SpO2 mode; re-applied on every connect. */
    public void setSpo2Mode(int mode) { spo2Mode = mode; }
    public int spo2Mode() { return spo2Mode; }

    /** Tonight's learned sleep window (ms). Outside it the band must not measure SpO2. */
    public void setSpo2Window(long startMs, long endMs) {
        spo2WinStart = startMs; spo2WinEnd = endMs;
    }

    /**
     * Mode-1 SpO2 scheduling: turn the band's 0x24 on only inside the learned sleep
     * window (fall-30min → wake+30min), off outside it. The band then measures SpO2
     * only while actually sleeping — no all-day battery drain for night-only data.
     * Mode 2 keeps 0x24 on all day. Runs every sync loop (~30 s granularity).
     */
    private void applySpo2Schedule() {
        if (phase != PHASE_READY || runner == null) return;
        if (spo2Mode == 2) {
            if (!spo2SensorOn) { if (sendSpo2Switch(true)) spo2SensorOn = true; }
            return;
        }
        if (spo2Mode != 1) return;
        long now = System.currentTimeMillis();
        // 学到的窗口是「某一晚」的绝对时间。Root 看门狗时代会话可以连续在线好几天，
        // 不能指望重连来刷新窗口：把窗口按 24 小时向前滚动到覆盖当前时刻——
        // 作息稳定时每晚窗口相同，这样每天的夜里都在窗口内、白天都在窗外。
        long winStart = spo2WinStart, winEnd = spo2WinEnd;
        if (winStart > 0 && winEnd > winStart && winEnd < now) {
            long dayMs = 24L * 3_600_000L;
            for (int i = 0; i < 60 && winEnd < now; i++) { winStart += dayMs; winEnd += dayMs; }
        }
        boolean inWindow = winStart > 0 && winEnd > winStart
                && now >= winStart && now <= winEnd;
        if (!inWindow && !spo2SensorOn) {
            // One-shot per window: log why the sensor is off so a missing night is
            // diagnosable from the timeline (window empty vs service not running).
            if (spo2WinStart <= 0) {
                Probe.post("hwhealth", "spo2 schedule | no window learned yet (fallback should set 21:00-08:00)");
            }
            return;
        }
        if (inWindow && !spo2SensorOn) {
            if (sendSpo2Switch(true)) { spo2SensorOn = true; Probe.post("hwhealth", "spo2 schedule | on for sleep window"); }
        } else if (!inWindow && spo2SensorOn) {
            if (sendSpo2Switch(false)) { spo2SensorOn = false; Probe.post("hwhealth", "spo2 schedule | off outside sleep window"); }
        }
    }

    /** Send only the 0x24 SpO2 switch; false when not connected (retried on next connect). */
    public boolean sendSpo2Switch(boolean on) {
        RequestRunner r = runner;
        if (phase != PHASE_READY || r == null) return false;
        try {
            r.sendOnly(new FitnessData.EnableAutomaticSpo.Request(r.params(), on));
            Probe.post("hwhealth", "autoSpO2 | " + (on ? "on" : "off"));
            return true;
        } catch (Throwable t) {
            Probe.post("hwhealth", "autoSpO2 fail | " + t.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 手环硬件是否报告脉搏波心律失常分析能力（扩展能力位 113/168/255，任一即真）。
     * 可在 UI 诊断里如实显示：不支持则无法开启，别再当 bug 追。
     */
    public boolean bandSupportsArrhythmia() {
        DeviceInit di = deviceInit;
        return di != null && di.expand != null
                && (xbit(di.expand, 113) || xbit(di.expand, 168) || xbit(di.expand, 255));
    }

    /**
     * 开/关手环端「脉搏波心律失常分析」：一次性下发 激活(900300004)、自动检测(900300002)、
     * 提醒(900300009) 三条 DataSync 配置命令，src=hw.health.ppgjsmodule → dst=hw.watch.health.arrhythmia
     * （照抄 GB HuaweiDataSyncArrhythmia，2025 新贡献）。开关会排队到同步线程，在能力清单上传
     * 之后执行——手环得先知道手机端支持该功能才接受激活。
     */
    public boolean setArrhythmiaEnabled(boolean on) {
        if (phase != PHASE_READY) return false;
        arrhythmiaOn = on;
        arrhythmiaWanted = true;
        arrhythmiaSent = false;
        arrhythmiaTries = 0;
        kick.offer(Boolean.TRUE);
        Probe.post("hwarhy", "switch | queued " + (on ? "on" : "off"));
        return true;
    }

    /**
     * 开/关手环端「睡眠呼吸暂停筛查」：下发 筛查(900300007)、睡眠呼吸监测(900300008) 两条
     * DataSync 配置命令，src=hw.health.apneajsmodule → dst=hw.watch.health.osa
     * （照抄 GB HuaweiDataSyncSleepApnea）。同样排在能力清单上传之后执行。
     */
    public boolean setSleepApneaEnabled(boolean on) {
        if (phase != PHASE_READY) return false;
        apneaOn = on;
        apneaWanted = true;
        apneaSent = false;
        apneaTries = 0;
        kick.offer(Boolean.TRUE);
        Probe.post("hwapnea", "switch | queued " + (on ? "on" : "off"));
        return true;
    }

    /**
     * 手环硬件是否报告睡眠呼吸暂停筛查能力（扩展能力位 107，GB supportsSleepApnea）。
     * 华为手环 9（TruSleep 4.0，二类医疗认证）支持；不支持时诊断页如实标注。
     */
    public boolean bandSupportsSleepApnea() {
        DeviceInit di = deviceInit;
        return di != null && di.expand != null && xbit(di.expand, 107);
    }

    /**
     * Force the capability list (arrhythmia / pwvdetection / ecganalysis / emotion) to be
     * uploaded again even if the band has a cached copy. Runs on the sync worker so the
     * 0x28 file-upload handshake never blocks the caller.
     */
    public boolean uploadHealthFeatures() {
        if (phase != PHASE_READY) return false;
        featDone = false;
        featTries = 0;
        featWanted = true;
        kick.offer(Boolean.TRUE);
        Probe.post("hwhealth", "features | pulse-wave/arrhythmia capability list queued");
        return true;
    }

    /**
     * Turn the band's automatic stress monitoring on (0x20/0x09 status 1) or off (status 2).
     * Turning it on requires a stored calibration — the same one Huawei Health computes from
     * a 60-second HRV measurement. Call {@link #calibrateStress()} first on a fresh band.
     */
    public boolean setStressEnabled(boolean enabled) {
        RequestRunner r = runner;
        if (phase != PHASE_READY || r == null) return false;
        HuaweiStressParser.StressData calib = StressSync.loadCalib(app);
        if (enabled && (calib == null || calib.score == 0 || calib.features.size() != 12)) return false;
        stressSwitchOff = !enabled;
        try {
            r.sendOnly(new Stress.AutomaticStress.Request(r.params(), (byte) (enabled ? 1 : 2),
                    enabled ? calib.score : (byte) 0,
                    enabled ? calib.features : null,
                    enabled ? (int) (calib.endTime / 1000L) : 0));
            Probe.post("hwstress", "switch | " + (enabled ? "on" : "off"));
            return true;
        } catch (Throwable t) {
            Probe.post("hwstress", "switch fail | " + t.getClass().getSimpleName());
            return false;
        }
    }

    /* ── 脉搏波心律失常分析开关（DataSync 0x37/0x01 配置命令） ────────────────── */

    /**
     * GB HuaweiDataSyncArrhythmia 的移植：src=hw.health.ppgjsmodule → dst=hw.watch.health.arrhythmia，
     *   激活/停用        configId 900300004  action 1  TLV{01: bool}
     *   自动检测          configId 900300002  action 1  TLV{01: bool}
     *   异常提醒          configId 900300009  action 1  TLV{01: bool}
     * 三条一起发；这些配置命令手环通常不回包（跟情绪开关一样按 no-reply 容忍处理）。
     * 返回 true 仅代表三条都写出去了。
     */
    private boolean sendArrhythmiaConfigs(RequestRunner rr, boolean on) throws InterruptedException {
        int[] ids = {900300004, 900300002, 900300009};
        String[] names = {"activate", "automatic", "alert"};
        boolean allOk = true;
        for (int i = 0; i < ids.length; i++) {
            try {
                HuaweiDataSyncCommon.ConfigData cd = new HuaweiDataSyncCommon.ConfigData();
                cd.configId = ids[i];
                cd.configAction = 1;
                cd.configData = new HuaweiTLV().put(0x01, on).serialize();
                java.util.List<HuaweiDataSyncCommon.ConfigData> list = new java.util.ArrayList<>();
                list.add(cd);
                HuaweiDataSyncCommon.ConfigCommandData d = new HuaweiDataSyncCommon.ConfigCommandData();
                d.setConfigDataList(list);
                HuaweiPacket req = new DataSync.ConfigCommand.Request(rr.params(),
                        "hw.health.ppgjsmodule", "hw.watch.health.arrhythmia", d);
                req.complete = true;
                try {
                    rr.call(req, 3000L, "arrhythmia " + names[i]);
                    Probe.post("hwarhy", names[i] + " | ok");
                } catch (InterruptedException ie) {
                    throw ie;
                } catch (RequestRunner.TimeoutException te) {
                    Probe.post("hwarhy", names[i] + " | sent, no reply");
                } catch (Throwable t) {
                    Probe.post("hwarhy", names[i] + " fail | " + t.getClass().getSimpleName());
                    allOk = false;
                }
            } catch (InterruptedException ie) {
                throw ie;
            } catch (Throwable t) {
                Probe.post("hwarhy", names[i] + " build fail | " + t.getClass().getSimpleName());
                allOk = false;
            }
        }
        Probe.post("hwarhy", "switch | " + (on ? "on" : "off") + " done ok=" + allOk);
        return allOk;
    }

    /* ── 睡眠呼吸暂停筛查开关（DataSync 0x37/0x01 配置命令） ────────────────── */

    /**
     * GB HuaweiDataSyncSleepApnea 的移植：src=hw.health.apneajsmodule → dst=hw.watch.health.osa，
     *   睡眠呼吸暂停筛查    configId 900300007  action 1  TLV{01: bool}
     *   睡眠呼吸监测        configId 900300008  action 1  TLV{01: bool}
     * 开启后手环夜间自动筛查，结果走 TruSleep 文件（rdi 呼吸紊乱指数）与字典类 500002（风险等级）。
     */
    private boolean sendApneaConfigs(RequestRunner rr, boolean on) throws InterruptedException {
        int[] ids = {900300007, 900300008};
        String[] names = {"screening", "breathe"};
        boolean allOk = true;
        for (int i = 0; i < ids.length; i++) {
            try {
                HuaweiDataSyncCommon.ConfigData cd = new HuaweiDataSyncCommon.ConfigData();
                cd.configId = ids[i];
                cd.configAction = 1;
                cd.configData = new HuaweiTLV().put(0x01, on).serialize();
                java.util.List<HuaweiDataSyncCommon.ConfigData> list = new java.util.ArrayList<>();
                list.add(cd);
                HuaweiDataSyncCommon.ConfigCommandData d = new HuaweiDataSyncCommon.ConfigCommandData();
                d.setConfigDataList(list);
                HuaweiPacket req = new DataSync.ConfigCommand.Request(rr.params(),
                        "hw.health.apneajsmodule", "hw.watch.health.osa", d);
                req.complete = true;
                try {
                    rr.call(req, 3000L, "sleep apnea " + names[i]);
                    Probe.post("hwapnea", names[i] + " | ok");
                } catch (InterruptedException ie) {
                    throw ie;
                } catch (RequestRunner.TimeoutException te) {
                    Probe.post("hwapnea", names[i] + " | sent, no reply");
                } catch (Throwable t) {
                    Probe.post("hwapnea", names[i] + " fail | " + t.getClass().getSimpleName());
                    allOk = false;
                }
            } catch (InterruptedException ie) {
                throw ie;
            } catch (Throwable t) {
                Probe.post("hwapnea", names[i] + " build fail | " + t.getClass().getSimpleName());
                allOk = false;
            }
        }
        Probe.post("hwapnea", "switch | " + (on ? "on" : "off") + " done ok=" + allOk);
        return allOk;
    }

    /* ── 心跳直播：逐拍 RRI 流（service 0x19） ─────────────────────────────── */

    /**
     * 开始一次「心跳直播」：开手环的逐拍测量，把心跳一拍一拍换算成心率。
     * <b>立刻返回</b>；进度和结果通过 {@link Hooks#onHrLive(HrLiveSession.Snapshot)}。
     *
     * <p>跟压力校准一样，测量期间占用同步循环（那几十秒不拉分钟数据），结束后恢复。
     * 一次是有限窗口：默认 60 秒，最长 3 分钟（<b>能不能开到 3 分钟未验证</b>）。
     * 手环 0x19 的推送节奏也没真机量过，所以 {@code snapshot().lagMs} 就是判断
     * 「这是此刻还是几秒前」的依据。</p>
     *
     * @param seconds 5..180，越界会被夹住
     * @return false = 还没连上手环 / 已经在测
     */
    public boolean hrLiveStart(int seconds) { return hrLiveStart(seconds, null); }

    /**
     * 同上，但把进度回调给你（{@link HrLiveSession.Callback} 给的是
     * bpm / bpmAvg / beats / lagMs / lastBeatMsAgo 五个数），方便别的壳薄薄一层转出去。
     */
    public boolean hrLiveStart(int seconds, HrLiveSession.Callback callback) {
        if (phase != PHASE_READY) return false;
        if (hrLiveSess != null || wantHrLiveSec > 0) return false;
        int secs = Math.max(HrLiveSession.MIN_SECONDS, Math.min(HrLiveSession.MAX_SECONDS, seconds));
        hrLiveCallback = callback;
        hrLiveSnap = HrLiveSession.Snapshot.starting(System.currentTimeMillis(), secs);
        wantHrLiveSec = secs;
        kick.offer(Boolean.TRUE);
        return true;
    }

    /** 中途停掉心跳直播（不等它退；下一个轮询点就会收尾）。 */
    public void hrLiveStop() {
        HrLiveSession s = hrLiveSess;
        if (s != null) { s.stop(); return; }
        wantHrLiveSec = 0;                                      // 还没轮到它开：撤掉这次请求
        if (hrLiveSnap != null && hrLiveSnap.running) hrLiveSnap = null;   // 别留一个假的「正在测」
    }

    /** 在测（或已请求、还没开始）吗。 */
    public boolean hrLiveRunning() { return hrLiveSess != null || wantHrLiveSec > 0; }

    /** 当前 / 最近一次心跳直播的快照；从来没测过 = null（结束后也保留最后一次）。 */
    public HrLiveSession.Snapshot hrLiveSnapshot() { return hrLiveSnap; }

    /**
     * Push a phone notification to the band (service 0x02 / command 0x01).
     * The app-side notification listener calls this through BandSyncService.
     *
     * @param app   sender label shown on the band
     * @param title optional title line
     * @param text  message body
     * @param type  one of {@link Notifications.NotificationType}
     * @return false when the link is not ready or the packet could not be built
     */
    public boolean sendNotification(String app, String title, String text, byte type) {
        return sendNotification(app, title, text, type, 0, "", "", "");
    }

    /** Clear a notification card on the band when the phone notification is dismissed. */
    public boolean removeNotification(byte type, String app, String key, int id,
                                      String channel, String category) {
        RequestRunner r = runner;
        if (phase != PHASE_READY || r == null) return false;
        try {
            sendPkt(new Notifications.NotificationRemoveAction(r.params(), type,
                    app == null ? "" : app, key == null ? "" : key, id,
                    channel == null ? "" : channel, category == null ? "" : category));
            Probe.post("hwnotify", "removed | " + app);
            return true;
        } catch (Throwable t) {
            Probe.post("hwnotify", "remove fail | " + t.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Full notification push with the identifiers needed to clear the card later from the band.
     * The extra arguments are metadata only; an empty key/id keeps the simple path identical.
     */
    public boolean sendNotification(String app, String title, String text, byte type,
                                    int notificationId, String notificationKey,
                                    String channelId, String category) {
        if (phase != PHASE_READY || runner == null) return false;
        try {
            RequestRunner r = runner;
            ArrayList<Notifications.NotificationActionRequest.TextElement> content = new ArrayList<>();
            String sender = app == null || app.isBlank() ? "手机" : app;
            content.add(new Notifications.NotificationActionRequest.TextElement(
                    (byte) Notifications.TextType.sender, (byte) 1, sender));
            if (title != null && !title.isEmpty()) {
                content.add(new Notifications.NotificationActionRequest.TextElement(
                        (byte) Notifications.TextType.title, (byte) 1, title));
            }
            content.add(new Notifications.NotificationActionRequest.TextElement(
                    (byte) Notifications.TextType.text, (byte) 1,
                    text == null ? "" : text));
            Notifications.NotificationActionRequest.AdditionalParams extra =
                    new Notifications.NotificationActionRequest.AdditionalParams();
            extra.notificationId = notificationId;
            extra.notificationKey = notificationKey == null ? "" : notificationKey;
            extra.channelId = channelId == null ? "" : channelId;
            extra.category = category == null ? "" : category;
            extra.supportsRemoveSingle = true;
            short msgId = (short) (System.currentTimeMillis() & 0x7FFF);
            HuaweiPacket pk = new Notifications.NotificationActionRequest(
                    r.params(), msgId, type, content, sender, extra);
            pk.complete = true;
            sendPkt(pk);
            Probe.post("hwnotify", "sent | " + sender);
            return true;
        } catch (Throwable t) {
            Probe.post("hwnotify", "fail | " + t.getClass().getSimpleName() + ":" + t.getMessage());
            return false;
        }
    }

    /** Forget the paired identity (next start pairs as a new device). */
    public void forget() {
        try { app.getSharedPreferences(PAIR_SP, Context.MODE_PRIVATE).edit().clear().apply(); } catch (Throwable ignored) { }
        try { app.getSharedPreferences(io.github.bandbridge.core.auth.AuthState.PREF_FILE, Context.MODE_PRIVATE).edit().clear().apply(); } catch (Throwable ignored) { }
        io.github.bandbridge.core.transport.HuaweiLink.forgetAddr(app);   // also forget the saved band address (autoConnect target)
    }

    /* ── lifecycle ──────────────────────────────────────────────────────────── */

    private void state(String s) { try { hooks.onState(s); } catch (Throwable ignored) { } }

    private void boot() {
        if (!want || link != null) return;
        phase = PHASE_SCAN;
        lastStage = "scan";
        link = new HuaweiLink(app, new HuaweiLink.Listener() {
            @Override public void onReady() { lastStage = "link.ready"; phase = PHASE_AUTH; state("auth"); startAuth(); }
            @Override public void onPacket(byte[] data) { PacketAssembler as = assembler; if (as != null) as.feed(data); }
            @Override public void onLost(String why) {
                lastStage = "link.lost:" + why;
                lastErr = why;
                gen++;
                Thread w = worker;
                if (w != null) { try { w.interrupt(); } catch (Throwable ignored) { } }
                assembler = null; runner = null; auth = null;
                if ("giveup".equals(why)) {
                    phase = PHASE_IDLE;
                    h.removeCallbacks(giveupRetry);
                    h.postDelayed(giveupRetry, GIVEUP_RETRY_MS);   // band out of range: retry sooner
                } else if (phase != PHASE_IDLE) phase = PHASE_SCAN;
                state("lost");
            }
        });
        link.start();
        state("scanning");
    }

    private final Runnable giveupRetry = () -> {
        if (!want) return;
        HuaweiLink l = link;
        if (l != null && !l.hasGivenUp()) return;
        teardown();
        want = true;
        boot();
    };

    private void teardown() {
        gen++;
        phase = PHASE_IDLE;
        auth = null; assembler = null; runner = null;
        if (link != null) { link.stop(); link = null; }
        Thread w = worker;
        worker = null;
        if (w != null) { try { w.interrupt(); } catch (Throwable ignored) { } }
    }

    private boolean isPaired() { try { return app.getSharedPreferences(PAIR_SP, Context.MODE_PRIVATE).getBoolean("paired", false); } catch (Throwable t) { return false; } }
    private void markPaired() { try { app.getSharedPreferences(PAIR_SP, Context.MODE_PRIVATE).edit().putBoolean("paired", true).apply(); } catch (Throwable ignored) { } }

    private void startAuth() {
        if (!want || link == null) return;
        final String addr = link.getAddr();
        final int myGen = ++gen;
        Thread old = worker;
        if (old != null && old.isAlive()) { try { old.interrupt(); } catch (Throwable ignored) { } }
        worker = new Thread(() -> {
            try {
                AuthFlow a = new AuthFlow(packet -> { HuaweiLink l = link; if (l != null) l.send(packet); }, app);
                a.setDeviceAddress(addr);
                a.setFirstConnection(!isPaired());
                assembler = new PacketAssembler(a.getParamsProvider(), new PacketAssembler.Sink() {
                    @Override public boolean onPacket(HuaweiPacket p) {
                        AuthFlow cur = auth;
                        if (cur != null && cur.isRunning()) { cur.onPacket(p); return true; }
                        RequestRunner r = runner;
                        return r != null && r.offer(p);
                    }
                    @Override public void onAsync(HuaweiPacket p) { onBandAsks(p, a); }
                });
                auth = a;
                boolean ok = a.run();
                if (myGen != gen) return;
                if (!ok) { lastErr = a.getLastError(); phase = PHASE_AUTH; state("authfail"); return; }
                markPaired();
                phase = PHASE_READY;
                Probe.post("hwauth", "ok | " + a.getAuthPath());

                RequestRunner rr = new RequestRunner(a.getParamsProvider(), slice -> { HuaweiLink l = link; if (l != null) l.send(slice); });
                runner = rr;
                DeviceInit init = new DeviceInit(rr);
                init.spo2Mode = spo2Mode;
                init.run();
                if (myGen != gen) return;
                deviceInit = init;
                state("ready");
                syncLoop(rr, myGen);
            } catch (Throwable t) {
                if (myGen != gen) return;
                lastErr = t.getClass().getSimpleName() + ":" + t.getMessage();
                phase = PHASE_AUTH;
                state("authfail");
            }
        }, "bandbridge-worker");
        worker.start();
    }

    /* ── what the band asks the phone (BLE callback thread: answer quickly, never block) ── */

    private void onBandAsks(HuaweiPacket p, AuthFlow a) {
        try {
            int svc = p.serviceId & 0xFF, cmd = p.commandId & 0xFF;
            if (svc == 0x01 && cmd == (DeviceConfig.PhoneInfo.id & 0xFF) && p instanceof DeviceConfig.PhoneInfo.Response) {
                DeviceConfig.PhoneInfo.Response r = (DeviceConfig.PhoneInfo.Response) p;
                r.parseTlv();
                HuaweiLink l = link;
                if (!r.isAck && l != null && r.info != null)
                    for (byte[] s : new DeviceConfig.PhoneInfo.Request(a.getParamsProvider(), r.info).serialize()) l.send(s);
            } else if (svc == 0x32 && cmd == 0x02) {                       // 生理期「改时间」：GB 回一个错误码 0x249F1（我们不管生理期）
                HuaweiPacket r = new HuaweiPacket(a.getParamsProvider());
                r.serviceId = 0x32; r.commandId = 0x02;
                r.setTlv(new HuaweiTLV().put(0x7f, 0x249F1));
                r.complete = true;
                HuaweiLink l = link;
                if (l != null) for (byte[] s : r.serialize()) l.send(s);
                Probe.post("hwasync", "menstrual modifyTime | answered");
            } else if (svc == 0x37 && cmd == 0x04) {                       // "new emotion data available"
                dictKick = true; kick.offer(Boolean.TRUE);
            } else if (p instanceof DataSync.ConfigCommand.Response) {     // featureManager asks for the feature list
                DataSync.ConfigCommand.Response cr = (DataSync.ConfigCommand.Response) p;
                cr.parseTlv();
                if ("featureManager".equals(cr.srcPackage) && !featDone) { featWanted = true; kick.offer(Boolean.TRUE); }
            } else if (svc == 0x0f && cmd == 0x04) {                       // weather
                boolean wants = p.getTlv() != null && p.getTlv().getAsInteger(0x7f, -1) == 0x000186AA;
                if (wants) { if (System.currentTimeMillis() - wxSentAt > 20000L) { wxWanted = true; kick.offer(Boolean.TRUE); } }
                else { wxAckOnly = true; kick.offer(Boolean.TRUE); }
            } else if (svc == 0x25) {                                      // music page
                onMusicPacket(p);
            } else if (svc == 0x0b && cmd == 0x01) {                       // find phone
                boolean start = p.getTlv() != null && p.getTlv().getBoolean(0x01, false);
                try { hooks.onFindPhone(start); } catch (Throwable ignored) { }
                HuaweiLink l = link;
                if (l != null) for (byte[] s : new FindPhone.StopRequest(a.getParamsProvider()).serialize()) l.send(s);
                Probe.post("hwlink", "findPhone | start=" + start);
            } else if (svc == 0x02 && cmd == 0x06) {                       // 手环端划掉通知 → 手机也要停掉系统通知
                String app = "", key = "", channel = "", category = "";
                int id = 0;
                try {
                    HuaweiTLV t = p.getTlv();
                    if (t != null) {
                        if (t.contains(0x02)) app = t.getString(0x02);
                        if (t.contains(0x03)) key = t.getString(0x03);
                        id = t.getAsInteger(0x04, 0);
                        if (t.contains(0x05)) channel = t.getString(0x05);
                        if (t.contains(0x06)) category = t.getString(0x06);
                    }
                } catch (Throwable ignored) { }
                try { hooks.onNotificationDismissed(app, key, id, channel, category); } catch (Throwable ignored) { }
                Probe.post("hwnotify", "band dismissed | " + app + " key=" + key);
            } else if (svc == 0x02 && cmd == 0x04) {                       // 手环端通知状态变化（如电话接起/拒接）
                boolean status = false;
                try {
                    HuaweiTLV t = p.getTlv();
                    if (t != null) {
                        // Status may be at top level (0x02) or inside 0x81 sub-TLV
                        if (t.contains(0x02)) {
                            status = Boolean.TRUE.equals(t.getBoolean(0x02));
                        } else {
                            HuaweiTLV inner = t.getObject(0x81);
                            if (inner != null && inner.contains(0x02)) {
                                status = Boolean.TRUE.equals(inner.getBoolean(0x02));
                            }
                        }
                    }
                } catch (Throwable ignored) { }
                if (status) {
                    try { hooks.onNotificationDismissed("电话", "", 0, "", "call"); } catch (Throwable ignored) { }
                }
                Probe.post("hwnotify", "band state change | status=" + status);
            } else if (svc == 0x07 && cmd == 0x0f) {                       // 生理期测量许可请求 → ACK 回 0x000186A0
                // 12-24 实测：手环每 ~2 s 就问一次、我们每题都 ACK，形成死循环——日志被刷爆
                // （2000 行预算只覆盖 1 小时），同步循环也被拖成热循环。改法：每会话只认真回
                // 前 5 次（够握手），之后静默忽略；日志只在第 1 次与第 5 次记一条。
                if (spoPermAcks < 5) {
                    HuaweiPacket r = new HuaweiPacket(a.getParamsProvider());
                    r.serviceId = 0x07; r.commandId = 0x0f;
                    r.setTlv(new HuaweiTLV().put(0x7f, 0x000186A0));
                    r.complete = true;
                    HuaweiLink l = link;
                    if (l != null) for (byte[] s : r.serialize()) l.send(s);
                    spoPermAcks++;
                    if (spoPermAcks == 1 || spoPermAcks == 5)
                        Probe.post("hwhealth", "spo permission | ack #" + spoPermAcks);
                }
            } else if (svc == 0x01 && cmd == (DeviceConfig.BatteryLevel.id_change & 0xFF)
                    && p instanceof DeviceConfig.BatteryLevel.Response) {
                int level = ((DeviceConfig.BatteryLevel.Response) p).level & 0xFF;
                try { hooks.onBandBattery(level); } catch (Throwable ignored) { }
                Probe.post("hwlink", "bandBattery | " + level + "%");
            } else {
                noteUnhandled(svc, cmd, p);
            }
        } catch (Throwable t) { Probe.post("hwasync", "fail | " + t.getClass().getSimpleName() + ":" + t.getMessage()); }
    }

    private int lastUnhandledKey = -1;
    private long lastUnhandledAt = 0;
    private int unhandledRepeats = 0;
    /** 生理期许可请求已认真回 ACK 的次数（>5 后静默忽略，防 2 s 一次的请求刷爆日志与 BLE）。 */
    private int spoPermAcks;

    /**
     * 手环主动发来、我们还不会回的包：记进探针（同一种 10 秒内只记一次，带上重复次数）。
     * 不同型号会问不同的东西（比如 Band 7 按侧边键弹引导页时手环可能在等手机回某条命令），
     * 有了这行才知道下一步该回什么。只记服务号 / 命令号和前 24 字节 TLV，不记别的。
     */
    private void noteUnhandled(int svc, int cmd, HuaweiPacket p) {
        int key = (svc << 8) | cmd;
        long now = System.currentTimeMillis();
        if (key == lastUnhandledKey && now - lastUnhandledAt < 10000L) { unhandledRepeats++; return; }
        String more = unhandledRepeats > 0 && lastUnhandledKey >= 0
                ? " (上一种又来了 " + unhandledRepeats + " 次)" : "";
        lastUnhandledKey = key; lastUnhandledAt = now; unhandledRepeats = 0;
        String tlv = "";
        try {
            if (p.getTlv() != null) {
                byte[] b = p.getTlv().serialize();
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < b.length && i < 24; i++) sb.append(String.format("%02x", b[i]));
                tlv = " tlv=" + sb;
            }
        } catch (Throwable ignored) { }
        Probe.post("hwasync", String.format("unhandled svc=0x%02x cmd=0x%02x%s%s", svc, cmd, tlv, more));
    }

    private void sendPkt(HuaweiPacket pk) { try { RequestRunner r = runner; if (r != null && phase == PHASE_READY) r.sendOnly(pk); } catch (Throwable ignored) { } }

    private void sendMusicInfo(boolean force) {
        try {
            RequestRunner r = runner;
            if (r == null || phase != PHASE_READY) return;
            JSONObject np = hooks.nowPlaying();
            String title = np == null ? "" : np.optString("title", "");
            String artist = np == null ? "" : np.optString("artist", "");
            boolean playing = np != null && np.optBoolean("playing", false);
            String sig = title + "|" + artist + "|" + playing + "|" + (np != null);
            if (!force && sig.equals(lastMusicSig)) return;
            lastMusicSig = sig;
            android.media.AudioManager am = (android.media.AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            byte maxV = (byte) am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
            byte curV = (byte) am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
            byte st = (byte) (np == null ? 0 : playing ? 3 : 2);
            r.sendOnly(new MusicControl.MusicInfo.Request(r.params(), artist, title, st, maxV, curV));
        } catch (Throwable t) { Probe.post("hwmusic", "info fail | " + t.getMessage()); }
    }

    private void onMusicPacket(HuaweiPacket p) throws Exception {
        RequestRunner r = runner;
        if (r == null) return;
        if (p instanceof MusicControl.MusicStatusResponse) {
            sendPkt(new MusicControl.MusicStatusRequest(r.params(), MusicControl.MusicStatusResponse.id, MusicControl.successValue));
            sendMusicInfo(true);
        } else if (p instanceof MusicControl.Control.Response) {
            MusicControl.Control.Response c = (MusicControl.Control.Response) p;
            c.parseTlv();
            if (!c.buttonPresent && !c.volumePresent) return;      // 100 = left the music page
            int raw = c.rawButton & 0xff;
            if (raw >= 1 && raw <= 6) hooks.musicButton(raw);
            if (c.volumePresent) {
                android.media.AudioManager am = (android.media.AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
                if (c.volume >= 0 && c.volume <= am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC))
                    am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, c.volume, 0);
            }
            sendPkt(new MusicControl.MusicStatusRequest(r.params(), MusicControl.Control.id, MusicControl.successValue));
            h.postDelayed(() -> sendMusicInfo(true), 400);
        }
    }

    private static boolean xbit(byte[] caps, int which) {
        if (caps == null || which >= caps.length * 8) return false;
        int bit = 1 << (which % 8);
        return (caps[which / 8] & bit) == bit;
    }

    /* ── sync loop (worker thread) ──────────────────────────────────────────── */

    private void syncLoop(RequestRunner rr, int myGen) throws InterruptedException {
        kick.clear();
        profileDirty = true; autoStressSent = false; featDone = false; featTries = 0; wxSentAt = 0; lastMusicSig = "";
        arrhythmiaSent = false; arrhythmiaTries = 0;
        apneaSent = false; apneaTries = 0;
        final Set<Integer> dictSkip = Collections.synchronizedSet(new HashSet<>());
        while (myGen == gen && phase == PHASE_READY) {
            long roundStartMs = System.currentTimeMillis();
            /* ⓪ 心跳直播（0x19 逐拍流）：她 / MCP 要了一次就这里跑。
               测量期间占用 worker 和 runner（跟压力校准一样，那一轮不拉分钟数据），跑完恢复。 */
            if (wantHrLiveSec > 0 && hrLiveSess == null) {
                final int secs = wantHrLiveSec;
                wantHrLiveSec = 0;
                runHrLive(rr, secs);
                if (myGen != gen) return;
            }

            /* ⓪b 表盘安装（用户选了本地表盘文件后跑一轮完整握手） */
            if (watchFaceJobFile != null && hrLiveSess == null) {
                final String wfFile = watchFaceJobFile;
                final byte[] wfData = watchFaceJobData;
                final WatchFaceCallback wfCb = watchFaceCallback;
                watchFaceJobFile = null;
                watchFaceJobData = null;
                watchFaceCallback = null;
                runWatchfaceInstall(rr, wfFile, wfData, wfCb);
                if (myGen != gen) return;
            }

            long now = System.currentTimeMillis() / 1000L;

            if (profileDirty) {
                DeviceInit.Profile pf = null;
                try { pf = hooks.profile(); } catch (Throwable ignored) { }
                if (pf != null) new DeviceInit(rr).sendProfile(pf);
                profileDirty = false;
            }

            /* ① heart rate / SpO2 / steps / resting HR — one record per minute on the band */
            long last = samples.lastTs();
            long from = last > 0 ? Math.max(last - 600, now - 10 * 86400L) : now - 3 * 86400L;
            List<StepSync.Sample> got = new StepSync(rr).quiet((round % 15) != 0).run((int) from, (int) now);
            if (myGen != gen) return;
            int added = samples.merge(got);
            if (added > 0) lastDataAt = System.currentTimeMillis();

            /* ② TruSleep (file download over 0x2C), every 30 min */
            DeviceInit di = deviceInit;
            if (di != null && System.currentTimeMillis() - lastTruAt > 30 * 60000L) {
                long lw = truSleep.lastWakeSec();
                long tFrom = lw > 0 ? Math.max(lw - 12 * 3600, now - 10 * 86400L) : now - 3 * 86400L;
                List<JSONObject> nights;
                if (xbit(di.expand, 143)) {
                    nights = new TruSleepSync(rr).run((int) tFrom, (int) now, di.expand);
                } else {
                    /* 老款手环（Band 7 等）没有字典式科学睡眠（扩展能力第 143 位）⇒ 走 GB 一直会拉的基础睡眠
                       0x07/0x0C → 0x07/0x0D（浅睡 / 深睡段），拼成一晚一晚，形状跟 TruSleep 一样 */
                    List<LegacySleepNights.Seg> segs = new ArrayList<>();
                    for (SleepSync.Seg g : new SleepSync(rr).run((int) tFrom, (int) now))
                        segs.add(new LegacySleepNights.Seg(g.start, g.end, g.type));
                    try { nights = LegacySleepNights.build(segs); }
                    catch (Throwable t) { nights = new ArrayList<>(); Probe.post("hwsleep", "build fail | " + t); }
                    Probe.post("hwsleep", "nights | " + nights.size());
                }
                if (myGen != gen) return;
                truSleep.merge(nights);
                lastTruAt = System.currentTimeMillis();
            }

            /* ②b 手环自己记录的运动（service 17），每 30 分钟一轮：真实类型 / 时长 / 卡路里 /
               距离直接来自手环的 workout 摘要，OPPO 健康按正确类型显示（徒步 = 506）。
               窗口取最近 7 天：手环存储有限，且刚结束的运动下一轮就能拉到。 */
            if (System.currentTimeMillis() - lastWorkoutAt > 30 * 60000L) {
                List<WorkoutSync.Summary> workouts = new WorkoutSync(rr).run((int) (now - 7 * 86400L), (int) now);
                if (myGen != gen) return;
                workoutSummaries = workouts;
                lastWorkoutAt = System.currentTimeMillis();
            }

            /* ②c 血氧按时段调度（模式 1）：只在学到的睡眠窗口内开 0x24，白天关 */
            applySpo2Schedule();

            /* ③ feature list (the band keeps asking featureManager for it).
               enableHealthFeatures() force-resets featTries, so an explicit user action
               or a fresh connect always re-uploads even if the band has a cached copy. */
            if (featWanted && !featDone && featTries < 4) {
                featWanted = false; featTries++;
                featDone = new FeatureUpload(rr).run("CN");
                if (myGen != gen) return;
            }

            /* ③b 脉搏波心律失常分析开关：必须在能力清单之后发（手环要先知道手机支持）。
               手环不支持该能力位就明确不发票，探针记一句，别的不动。 */
            if (arrhythmiaWanted && featTries == 0 && !featDone && featTries < 4) {
                // 用户开了心律失常但没开能力清单：先补一次清单上传，下一轮再发开关。
                featWanted = true;
            }
            if (arrhythmiaWanted && featTries > 0 && !arrhythmiaSent && arrhythmiaTries < 3) {
                arrhythmiaWanted = false; arrhythmiaTries++;
                if (!bandSupportsArrhythmia()) {
                    Probe.post("hwarhy", "skip | band expand capability bit 113/168/255 not set");
                    arrhythmiaSent = true;          // 本轮不再重试；UI 可见不支持
                } else {
                    arrhythmiaSent = sendArrhythmiaConfigs(rr, arrhythmiaOn);
                    if (myGen != gen) return;
                    if (!arrhythmiaSent) arrhythmiaWanted = true;   // 下一轮重试（最多 3 次）
                }
            }

            /* ③c 睡眠呼吸暂停筛查开关：跟心律失常一样排在能力清单之后。 */
            if (apneaWanted && featTries == 0 && !featDone && featTries < 4) {
                featWanted = true;                             // 先补能力清单
            }
            if (apneaWanted && featTries > 0 && !apneaSent && apneaTries < 3) {
                apneaWanted = false; apneaTries++;
                if (!bandSupportsSleepApnea()) {
                    Probe.post("hwapnea", "skip | band expand capability bit 107 not set");
                    apneaSent = true;                          // 本轮不再重试；UI 可见不支持
                } else {
                    apneaSent = sendApneaConfigs(rr, apneaOn);
                    if (myGen != gen) return;
                    if (!apneaSent) apneaWanted = true;         // 下一轮重试（最多 3 次）
                }
            }

            /* ④ weather */
            if (wxAckOnly) { wxAckOnly = false; new WeatherSync(rr, false, false).ackDevice(); }
            if (wxWanted || System.currentTimeMillis() - wxSentAt > 60 * 60000L) {
                wxWanted = false;
                JSONObject wx = null;
                try { wx = hooks.weather(); } catch (Throwable t) {
                    Probe.post("hwweather", "weather() threw: " + t.getClass().getSimpleName());
                }
                if (wx != null) {
                    WeatherSync ws = new WeatherSync(rr, di != null && xbit(di.expand, 0x2f), di != null && xbit(di.expand, 0xc0));
                    if (ws.send(wx)) wxSentAt = System.currentTimeMillis();
                } else {
                    wxSentAt = System.currentTimeMillis() - 55 * 60000L;   // look again in 5 min
                    try { hooks.weatherNeeded(); } catch (Throwable ignored) { }
                    Probe.post("hwweather", "weather() returned null — no data source available");
                }
                if (myGen != gen) return;
            }

            /* ⑤ stress: calibration on request, download every 30 min, enable auto-stress
               once a calibration exists. The band may already hold stress readings measured
               under Huawei Health, so the download must NOT be gated on a local calibration —
               download() itself stores the newest reading's features as the new calibration,
               which then lets enableAuto() keep the band measuring on its own. */
            StressSync ssy = new StressSync(rr, app);
            if (wantCalib) {
                wantCalib = false;
                calibRunning = true;
                try {
                    hooks.onCalibration("measuring", 60, 0);
                    HuaweiStressParser.StressData cd = ssy.calibrate((left, beats) -> hooks.onCalibration("measuring", left, beats));
                    if (cd != null) { autoStressSent = true; hooks.onCalibration("done", cd.score & 0xff, cd.level & 0xff); }
                    else hooks.onCalibration("fail", 0, 0);
                } finally { calibRunning = false; }
                if (myGen != gen) return;
            }
            if (System.currentTimeMillis() - lastStressAt > 30 * 60000L) {
                long lm = stress.lastMs() / 1000L;
                long sFrom = lm > 0 ? Math.max(lm - 3600, now - 10 * 86400L) : now - 3 * 86400L;
                List<JSONObject> sr = ssy.download((int) sFrom, (int) now);
                if (myGen != gen) return;
                stress.merge(sr);
                lastStressAt = System.currentTimeMillis();
            }
            if (!stressSwitchOff && !autoStressSent && StressSync.loadCalib(app) != null) {
                autoStressSent = ssy.enableAuto(null);
            }

            /* ⑥ emotion (P2P data dictionary): when the band says there is new data, or every 10 min */
            if (dictKick || System.currentTimeMillis() - lastDictAt > 10 * 60000L) {
                dictKick = false;
                DictSync ds = new DictSync(rr);
                for (int cls : DICT_CLASSES) {
                    if (dictSkip.contains(cls)) continue;
                    long lm = emotion.lastMs();
                    long dFrom = lm > 0 ? Math.max(lm + 1000, System.currentTimeMillis() - 10 * 86400000L) : System.currentTimeMillis() - 7 * 86400000L;
                    List<JSONObject> recs = ds.fetch(cls, dFrom);
                    if (myGen != gen) return;
                    if (ds.lastFailed) dictSkip.add(cls);
                    emotion.merge(recs);
                }
                /* ⑥b 睡眠呼吸暂停筛查结果（字典类 500002）：独立的 store，别跟情绪混。 */
                if (!dictSkip.contains(DictSync.SLEEP_APNEA)) {
                    long lm = apnea.lastMs();
                    long dFrom = lm > 0 ? Math.max(lm + 1000, System.currentTimeMillis() - 10 * 86400000L) : System.currentTimeMillis() - 7 * 86400000L;
                    List<JSONObject> recs = ds.fetch(DictSync.SLEEP_APNEA, dFrom);
                    if (myGen != gen) return;
                    if (ds.lastFailed) dictSkip.add(DictSync.SLEEP_APNEA);
                    apnea.merge(recs);
                }
                lastDictAt = System.currentTimeMillis();
            }

            try { hooks.onData(added); } catch (Throwable ignored) { }
            round++;
            // 30 s 而不是 60 s：保持 FE01/FE02 上有华为私有协议包往返，避免手环固件
            // 因「长时间无人问津」主动断连。数据落库频率由 HealthBridge 的节流控制。
            // 12-24：无论如何两轮间隔不小于 10 s——手环许可请求风暴曾把循环拖成 2 s 一轮，
            // 日志与 BLE 都被刷爆。
            long roundTookMs = System.currentTimeMillis() - roundStartMs;
            kick.poll(Math.max(SYNC_IDLE_MS, 10_000L - roundTookMs), TimeUnit.MILLISECONDS);
        }
    }

    /**
     * 安装一个本地表盘（.hwt 解包后的 watchface.bin）。排队到同步线程跑：
     * ① 27/01 探测能力位（手环是否支持表盘 / 是否校验华为签名）→ ② 27/03 声明 →
     * ③ 28/02 文件信息 → ④ 手环驱动的分块上传握手（28/04 应答、28/05 分块、28/07 结果）→
     * ⑤ 27/05 type2 确认 → 27/03 激活。
     */
    public boolean installWatchface(String fileName, byte[] data, WatchFaceCallback cb) {
        if (phase != PHASE_READY || data == null || data.length == 0) return false;
        watchFaceJobFile = fileName;
        watchFaceJobData = data;
        watchFaceCallback = cb;
        kick.offer(Boolean.TRUE);
        Probe.post("hwface", "install queued | " + fileName + " " + data.length + "B");
        return true;
    }

    /** 最近一次表盘探测结果（UI 诊断用）。 */
    public String watchFaceProbeInfo() { return watchFaceProbeInfo; }
    private volatile String watchFaceProbeInfo = "";

    /** 手环已安装的表盘列表（27/02）：[{fileName, version, isCurrent}]，失败返回 null。 */
    public org.json.JSONArray readInstalledWatchfaces() {
        if (phase != PHASE_READY) return null;
        try {
            HuaweiPacket raw = runner.call(new Watchface.DeviceWatchInfo.Request(runner.params()), 5000, "wf list");
            if (raw == null) return null;
            HuaweiTLV t = raw.getTlv();
            if (t == null || !t.contains(0x81)) return null;
            org.json.JSONArray out = new org.json.JSONArray();
            for (HuaweiTLV item : t.getObject(0x81).getObjects(0x82)) {
                Watchface.InstalledWatchfaceInfo info = new Watchface.InstalledWatchfaceInfo(item);
                org.json.JSONObject o = new org.json.JSONObject();
                try {
                    o.put("fileName", info.fileName);
                    o.put("version", info.version);
                    o.put("isCurrent", info.isCurrent());
                    out.put(o);
                } catch (Throwable ignored) { }
            }
            Probe.post("hwface", "installed list | n=" + out.length());
            return out;
        } catch (Throwable failure) {
            Probe.post("hwface", "list fail | " + failure.getClass().getSimpleName());
            return null;
        }
    }

    /** 激活（切换到）一个已安装的表盘：27/03 operation 1。 */
    /** 激活（切换到）一个已安装的表盘：27/03 operation 1。返回 null=未连接，""=成功，否则失败原因。 */
    public String activateWatchface(int faceId, String version) {
        if (phase != PHASE_READY) return "手环未连接";
        try {
            HuaweiPacket resp = runner.call(new Watchface.WatchfaceOperation.Request(runner.params(), faceId, version, 1, null), 6000, "wf activate");
            if (resp == null) return "切换无响应";
            HuaweiTLV t = resp.getTlv();
            int status = t == null ? 0 : t.getAsInteger(0x7f, 0);
            Probe.post("hwface", "activate | status=" + status);
            if (status != 0 && status != 0x100000) return "手环拒绝切换（status=" + status + "，可能校验签名或该表盘不可切换）";
            return "";
        } catch (Throwable failure) {
            Probe.post("hwface", "activate fail | " + failure.getClass().getSimpleName());
            return "切换异常：" + failure.getClass().getSimpleName();
        }
    }

    /* ── 心跳直播（worker 线程内；把 0x19 逐拍流当心率用） ─────────────────── */

    /**
     * 跑一次心跳直播。这里的顺序很重要：
     * 先 {@code start()}（HrLiveSession 自己起线程），再 {@code awaitFinished()} —— 
     * 测量期间这个 worker 只等着，不碰 {@link RequestRunner}，所以 runner 的所有权是清楚的。
     */
    private void runHrLive(RequestRunner rr, int seconds) {
        final HrLiveSession.Callback user = hrLiveCallback;
        hrLiveCallback = null;
        final HrLiveSession sess = new HrLiveSession(rr);
        hrLiveSess = sess;
        HrLiveSession.Callback relay = new HrLiveSession.Callback() {
            @Override public void onUpdate(int bpm, int bpmAvg, int beats, long lagMs, long lastBeatMsAgo) {
                HrLiveSession.Snapshot snap = sess.snapshot();
                if (snap != null) emitHrLive(snap);
                if (user != null) {
                    try { user.onUpdate(bpm, bpmAvg, beats, lagMs, lastBeatMsAgo); } catch (Throwable ignored) { }
                }
            }

            @Override public void onEnd(HrLiveSession.Snapshot snap) {
                emitHrLive(snap);
                if (user != null) { try { user.onEnd(snap); } catch (Throwable ignored) { } }
            }
        };
        try {
            sess.start(seconds, relay);
            long wait = seconds * 1000L + HrLiveSession.HOST_WAIT_MARGIN_MS;
            if (!sess.awaitFinished(wait)) {
                Probe.post("hwlive", "stuck | " + seconds + "s 还没结束，主动停");
                sess.stop();
                sess.awaitFinished(5000L);
            }
        } catch (Throwable t) {
            Probe.post("hwlive", "fail | " + t.getClass().getSimpleName() + ":" + t.getMessage());
        } finally {
            hrLiveSess = null;
        }
    }

    /* ── 表盘安装（worker 线程内；0x27/0x28 joyofit 流程移植） ───────────────── */

    /**
     * 一轮完整安装：① 27/01 探测（手环表盘能力 + 是否校验华为签名）→ ② 27/03 声明
     * → ③ 28/02 文件信息 → ④ 手环驱动的分块上传（28/04 应答、28/05 分块、28/07 结果）
     * → ⑤ 27/05 type2 确认 → 27/03 激活。签名未带：若手环有签名校验位，
     * 装完约 3 秒后会被删（27/05 type3）——如实回报。
     */
    private void runWatchfaceInstall(RequestRunner rr, String fileName, byte[] data, WatchFaceCallback cb) {
        int code = 3;
        String detail = "";
        try {
            /* ① 能力探测 */
            HuaweiPacket raw = rr.call(new Watchface.WatchfaceParams.Request(rr.params()), 6000, "wf params");
            if (raw == null) { code = 2; detail = "手环未响应 0x27 表盘服务（可能不支持表盘）"; finishWatchface(cb, code, detail); return; }
            HuaweiTLV t = raw.getTlv();
            int width = t == null ? 0 : t.getAsInteger(0x02, 0);
            int height = t == null ? 0 : t.getAsInteger(0x03, 0);
            String maxVer = t == null ? "" : (t.contains(0x01) ? t.getString(0x01) : "");
            int caps = t == null ? 0 : t.getAsInteger(0x11, 0);
            watchFaceProbeInfo = "size=" + width + "x" + height + " maxVer=" + maxVer
                    + " caps=0x" + Integer.toHexString(caps)
                    + ((caps & 0x08) != 0 ? " 签名校验=开" : " 签名校验=关");
            Probe.post("hwface", "params | " + watchFaceProbeInfo);
            if ((caps & 0x08) != 0) Probe.post("hwface", "warn | 手环校验华为签名：本地表盘可能被删除");

            /* ② 声明：id_version 文件名 */
            String faceId, version;
            int under = fileName.indexOf('_');
            if (under > 0) { faceId = fileName.substring(0, under); version = fileName.substring(under + 1); }
            else { faceId = String.valueOf(100000000 + (int) (Math.random() * 900000000L)); version = "1.0.0"; }
            int faceIdInt;
            try { faceIdInt = Integer.parseInt(faceId); } catch (Throwable bad) { faceIdInt = 1; }

            HuaweiPacket ann = rr.call(new Watchface.WatchfaceOperation.Request(rr.params(), faceIdInt, version, 1, null), 6000, "wf announce");
            if (ann == null) { code = 3; detail = "声明无响应"; finishWatchface(cb, code, detail); return; }
            HuaweiTLV at = ann.getTlv();
            int needReceive = at == null ? 0 : at.getAsInteger(0x04, 0);
            int annStatus = at == null ? -1 : at.getAsInteger(0x7f, -1);
            Probe.post("hwface", "announce | needReceive=" + needReceive + " status=" + annStatus);
            if (annStatus != 0 && annStatus != 0x100000) { code = 3; detail = "声明被拒 status=" + annStatus; finishWatchface(cb, code, detail); return; }

            /* ③④ 上传握手：手环驱动 */
            int fileId = 1 + (int) (Math.random() * 200);
            rr.openStream(0x28, -1, 0x27);
            try {
                rr.sendOnly(new FileUpload.FileInfoSend.Request(rr.params(), data.length, fileName,
                        FileUpload.Filetype.watchface, null, null, null, null));
                long deadline = System.currentTimeMillis() + 120_000L;
                boolean uploadOk = false, confirmed = false, deleted = false;
                int unitSize = 0;
                while (System.currentTimeMillis() < deadline) {
                    HuaweiPacket p = rr.pollStream(3000);
                    if (p == null) continue;
                    HuaweiTLV pt = p.getTlv();
                    if (pt == null) continue;
                    int svc = p.serviceId & 0xFF, cmd = p.commandId & 0xFF;
                    if (svc == 0x28 && cmd == 0x04) {                       // consult ack
                        unitSize = pt.getAsInteger(0x05, 0);
                        if (unitSize <= 0) unitSize = 200;
                        rr.sendOnly(new FileUpload.FileUploadConsultAck.Request(rr.params(), (byte) 0, (byte) (pt.getByte(0x01, (byte) 0) & 0xFF)));
                        Probe.post("hwface", "consult answered | unit=" + unitSize);
                    } else if (svc == 0x28 && cmd == 0x05) {              // chunk request
                        int uploaded = pt.getAsInteger(0x02, 0);
                        int next = pt.getAsInteger(0x03, unitSize);
                        int pos = uploaded, idx = uploaded / unitSize;
                        while (pos < uploaded + next && pos < data.length) {
                            int len = Math.min(unitSize, data.length - pos);
                            rr.sendOnly(new FileUpload.FileNextChunkSend(rr.params(), (byte) fileId, idx, pos,
                                    java.util.Arrays.copyOfRange(data, pos, pos + len)));
                            pos += len; idx++;
                        }
                        Probe.post("hwface", "chunk | uploaded=" + uploaded + "/" + data.length);
                    } else if (svc == 0x28 && cmd == 0x07) {              // result
                        int status = pt.getByte(0x02, (byte) 0);
                        rr.sendOnly(new FileUpload.FileUploadResult.Request(rr.params(), (byte) fileId));
                        uploadOk = status == 1;
                        Probe.post("hwface", "upload result | ok=" + uploadOk + " status=" + status);
                        break;
                    } else if (svc == 0x27 && cmd == 0x05) {              // confirm
                        int reportType = pt.getAsInteger(0x03, 0);
                        rr.sendOnly(new Watchface.WatchfaceConfirm.Request(rr.params()));
                        Probe.post("hwface", "confirm | type=" + reportType);
                        if (reportType == 2) confirmed = true;
                        else if (reportType == 3) deleted = true;
                    }
                }
                if (deleted) { code = 4; detail = "手环校验华为签名，本地表盘被删除（能力位含签名校验）"; }
                else if (!uploadOk) { code = 3; detail = "上传失败（空间不足 / 文件被拒）"; }
                else if (confirmed) {
                    /* ⑤ 激活 */
                    HuaweiPacket act = rr.call(new Watchface.WatchfaceOperation.Request(rr.params(), faceIdInt, version, 1, null), 6000, "wf activate");
                    finishWatchface(cb, 1, act == null ? "已激活（未等回执）" : "表盘已安装并激活");
                    return;
                } else { code = 3; detail = "上传完成但手环未确认（超时）"; }
            } finally {
                rr.closeStream();
            }
        } catch (Throwable failure) {
            code = 3;
            detail = "安装异常：" + failure.getClass().getSimpleName();
            Probe.post("hwface", "fail | " + failure);
        }
        finishWatchface(cb, code, detail);
    }

    private void finishWatchface(WatchFaceCallback cb, int code, String detail) {
        watchFaceProbeInfo = watchFaceProbeInfo;   // keep probe info for UI
        Probe.post("hwface", "done | code=" + code + " " + detail);
        if (cb != null) { try { cb.onResult(code, detail); } catch (Throwable ignored) { } }
        try { hooks.onWatchfaceResult(code, detail); } catch (Throwable ignored) { }
    }

    private void emitHrLive(HrLiveSession.Snapshot snap) {
        hrLiveSnap = snap;
        try { hooks.onHrLive(snap); } catch (Throwable ignored) { }
    }
}
