package io.github.lynnhou.bridge;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

/**
 * Local identity shared by the BLE session and the OPPO Health hook side.
 *
 * <p>The bridge device id is the exact string OPPO Health uses to bind the wearable. It must
 * stay byte-for-byte stable across app updates: rotating it would make OPPO Health treat the
 * band as a brand new device, orphaning the pairing and every historical record. New
 * installations use the neutral {@code o2o_hw_} prefix; installs that already carry the
 * upstream {@code miband11_} id keep it verbatim (see {@link #isBridgeId}).</p>
 *
 * <p>Besides the identity, this holds the latest sync metrics as individual keys so the UI
 * can render a real dashboard instead of parsing a multi-line string.</p>
 */
public final class BridgePrefs {
    private static final String FILE = "bridge_prefs";
    private static final String KEY_MAC = "oppo_mac";
    private static final String KEY_DEVICE_ID = "oppo_device_id";
    private static final String KEY_ENABLED = "bridge_enabled";

    /** Neutral prefix used for brand-new installations. */
    public static final String ID_PREFIX = "o2o_hw_";
    /** Upstream prefix kept for compatibility with already-bound devices. */
    public static final String ID_PREFIX_LEGACY = "miband11_";

    private BridgePrefs() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** True for any bridge id this app has ever issued (new neutral or legacy upstream). */
    public static boolean isBridgeId(String id) {
        return id != null && (id.startsWith(ID_PREFIX) || id.startsWith(ID_PREFIX_LEGACY));
    }

    /** Locally administered MAC (02:xx:xx:xx:xx:xx), persisted once and reused. */
    public static String mac(Context context) {
        SharedPreferences p = prefs(context);
        String mac = p.getString(KEY_MAC, null);
        if (mac != null && !mac.isBlank()) return mac;
        String raw = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        mac = ("02:" + raw.substring(2, 4) + ":" + raw.substring(4, 6) + ":"
                + raw.substring(6, 8) + ":" + raw.substring(8, 10) + ":"
                + raw.substring(10, 12)).toUpperCase(Locale.ROOT);
        p.edit().putString(KEY_MAC, mac).apply();
        return mac;
    }

    /**
     * The synthetic band id OPPO Health expects. An already stored id is returned untouched,
     * so an in-place update never re-binds the device.
     */
    public static String deviceId(Context context) {
        SharedPreferences p = prefs(context);
        String id = p.getString(KEY_DEVICE_ID, null);
        if (isBridgeId(id)) return id;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(mac(context).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            id = ID_PREFIX + HexFormat.of().formatHex(digest);
        } catch (Exception impossible) {
            throw new IllegalStateException("DEVICE_ID_UNAVAILABLE", impossible);
        }
        p.edit().putString(KEY_DEVICE_ID, id).apply();
        return id;
    }

    /** Human-facing alias shown in the UI; never exposes the raw internal binding id. */
    public static String publicBridgeId(Context context) {
        String id = deviceId(context);
        String hex = id.contains("_") ? id.substring(id.lastIndexOf('_') + 1) : id;
        if (hex.length() > 6) hex = hex.substring(0, 6);
        return "O2O-HW-" + hex.toUpperCase(Locale.ROOT);
    }

    /** Persist the user's intent so an update / reboot can restore the bridge automatically. */
    public static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    public static void setStatus(Context context, String status) {
        prefs(context).edit().putString("status", status).apply();
    }

    public static String status(Context context) {
        return prefs(context).getString("status", "未启动");
    }

    /** Persist one sync round for the dashboard. */
    public static void setMetrics(Context context, String device, int written, int duplicates,
            int failed, int samples, int nights, int pending, long lastDataAt,
            String stage, String error, String headline) {
        prefs(context).edit()
                .putString("device", device)
                .putInt("written", written)
                .putInt("duplicates", duplicates)
                .putInt("failed", failed)
                .putInt("samples", samples)
                .putInt("nights", nights)
                .putInt("pending", pending)
                .putLong("lastDataAt", lastDataAt)
                .putString("stage", stage == null ? "" : stage)
                .putString("error", error == null ? "" : error)
                .putString("headline", headline)
                .putLong("metricsAt", System.currentTimeMillis())
                .apply();
        if (written > 0 || nights > 0 || samples > 0) {
            SyncLog.append(context, "sync", "同步完成 · 写入 OPPO 健康 " + written
                    + " 条（重复 " + duplicates + "，失败 " + failed + "）· 样本 " + samples
                    + " 格 · 睡眠 " + nights + " 晚 · 待写入 " + pending);
        }
        // Data was really accepted by OPPO Health: keep a diagnosable overnight trace
        // (12h — the 30 min window used to wipe out exactly the night evidence we need
        // to debug "no SpO2 overnight" reports; MAX_LINES caps the file regardless).
        if (written > 0 && logAutoTrim(context)) {
            SyncLog.trimToRecent(context, 12 * 3_600_000L);
        }
    }

    /** Number of workout sessions recognised in the most recent sync round. */
    public static void setWorkouts(Context context, int count) {
        prefs(context).edit().putInt("workouts", count).apply();
    }

    public static int workouts(Context context) { return prefs(context).getInt("workouts", 0); }

    /* ── 压力 / 音乐 / 持久连接诊断 ───────────────────────────────────────── */

    /** Throttle for HealthBridge: the 30 s link-keepalive poll must not double DB writes. */
    public static void setLastSyncAt(Context context, long at) {
        prefs(context).edit().putLong("lastSyncAt", at).apply();
    }

    public static long lastSyncAt(Context context) { return prefs(context).getLong("lastSyncAt", 0); }

    /** Pressure minutes written in the most recent sync round. */
    public static void setStress(Context context, int count) {
        prefs(context).edit().putInt("stress", count).apply();
    }

    public static int stress(Context context) { return prefs(context).getInt("stress", 0); }

    /** What the band's music page is currently showing (or a short hint when idle). */
    public static void setMedia(Context context, String text) {
        prefs(context).edit().putString("media", text == null ? "" : text).apply();
    }

    public static String media(Context context) { return prefs(context).getString("media", ""); }

    /** Start of the current uninterrupted link, for the "persistent connection" row. */
    public static void noteConnected(Context context) {
        prefs(context).edit().putLong("connectedSince", System.currentTimeMillis()).apply();
    }

    public static long connectedSince(Context context) {
        return prefs(context).getLong("connectedSince", 0);
    }

    public static void noteReconnect(Context context) {
        SharedPreferences p = prefs(context);
        p.edit().putInt("reconnects", p.getInt("reconnects", 0) + 1).apply();
    }

    public static int reconnects(Context context) { return prefs(context).getInt("reconnects", 0); }

    /** Touched by the 20 s link heartbeat so a frozen service is visible in diagnostics. */
    public static void noteKeepalive(Context context) {
        prefs(context).edit().putLong("keepaliveAt", System.currentTimeMillis()).apply();
    }

    public static long keepaliveAt(Context context) { return prefs(context).getLong("keepaliveAt", 0); }

    /* ── 闹钟 / 压力开关 / 电量 / 通知策略 ───────────────────────────────── */

    /* ── 开关见证（witness）：这四个健康开关已连续两晚在夜里被外部改写（应用内
       无任何代码路径会写 false，且同期其他偏好如血氧模式完好）。UI 每次真实
       切换都会同步写进独立的 bridge_witness 文件；服务每次启动时对照两份值，
       不一致即以见证为准还原并记日志——无论是什么在夜里改写主文件，开关不再
       丢失。见证独立成文件：主文件被整份回滚时见证仍在。 */

    private static SharedPreferences witness(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences("bridge_witness", Context.MODE_PRIVATE);
    }

    private static void noteWitness(Context context, String key, boolean enabled) {
        witness(context).edit().putBoolean(key, enabled).apply();
    }

    /**
     * 首次调用时把见证播种为当前值（不改变行为）；此后发现主偏好与见证不一致
     * （外部改写）则以见证为准还原。返回已还原项的描述，空串 = 无需修复。
     */
    public static String healHealthSwitches(Context context) {
        SharedPreferences main = prefs(context), wit = witness(context);
        StringBuilder fixed = new StringBuilder();
        for (int i = 0; i < WITNESS_KEYS.length; i++) {
            String key = WITNESS_KEYS[i];
            if (!wit.contains(key)) {
                wit.edit().putBoolean(key, main.getBoolean(key, true)).apply();
                continue;
            }
            boolean want = wit.getBoolean(key, true);
            if (main.getBoolean(key, true) != want) {
                main.edit().putBoolean(key, want).apply();
                if (fixed.length() > 0) fixed.append("、");
                fixed.append(WITNESS_LABELS[i]).append(want ? "（开）" : "（关）");
            }
        }
        return fixed.toString();
    }

    private static final String[] WITNESS_KEYS =
            {"stressSwitch", "healthSensors", "healthFeatures", "arrhythmiaSwitch"};
    private static final String[] WITNESS_LABELS =
            {"自动压力检测", "连续心率/TruSleep", "能力清单", "心律失常"};

    /** User's intent for the band's automatic stress switch; re-applied on every connect. */
    public static void setStressSwitch(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("stressSwitch", enabled).apply();
        noteWitness(context, "stressSwitch", enabled);
    }
    public static boolean stressSwitch(Context context) { return prefs(context).getBoolean("stressSwitch", true); }

    /**
     * Software-side health switches, mirroring what Huawei Health re-sends on every connect.
     * The master switch defaults on so a freshly reset band immediately gets continuous HR /
     * TruSleep, the automatic stress switch and the pulse-wave / arrhythmia capability list.
     * SpO2 is deliberately NOT part of this anymore: all-day continuous SpO2 (0x24) drains
     * battery and can low-temperature-burn the wrist, and Huawei Health's own default is
     * OFF (the band then only measures during sleep and manual checks). It has its own
     * preference below.
     */
    public static void setHealthSensors(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("healthSensors", enabled).apply();
        noteWitness(context, "healthSensors", enabled);
    }
    public static boolean healthSensors(Context context) {
        return prefs(context).getBoolean("healthSensors", true);
    }

    /**
     * 血氧监测模式：0 = 关闭（默认），1 = 睡眠自动监测，2 = 全天连续监测。
     * 睡眠血氧由 TruSleep 采集、软件端写入 OPPO；全天连续另发 FitnessData 0x24。
     */
    public static void setSpo2Mode(Context context, int mode) {
        prefs(context).edit().putInt("spo2Mode", mode).apply();
    }
    public static int spo2Mode(Context context) {
        return prefs(context).getInt("spo2Mode", 0);
    }

    /**
     * 学到的睡眠窗口（毫秒绝对时间，用于模式 1 的血氧按时段开关）：
     * 睡前 30 分钟开血氧、醒来 30 分钟后关——白天不测、不耗电。
     * 由 HealthBridge.syncSleep 每轮用最近一晚的入睡/醒来时间更新；
     * 没有历史时用默认窗（22:30–07:30）。
     */
    public static void setSpo2Window(Context context, long startMs, long endMs) {
        prefs(context).edit().putLong("spo2WinStart", startMs).putLong("spo2WinEnd", endMs).apply();
    }
    public static long spo2WinStart(Context context) {
        return prefs(context).getLong("spo2WinStart", 0);
    }
    public static long spo2WinEnd(Context context) {
        return prefs(context).getLong("spo2WinEnd", 0);
    }

    public static void setHealthFeatures(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("healthFeatures", enabled).apply();
        noteWitness(context, "healthFeatures", enabled);
    }
    public static boolean healthFeatures(Context context) {
        return prefs(context).getBoolean("healthFeatures", true);
    }

    /**
     * 脉搏波心律失常分析（激活 + 自动检测 + 提醒）开关；连接就绪时在能力清单之后下发。
     * 默认开：华为运动健康本来也要用户在 App 里激活一次，O2O 直接代发，跟其余健康开关一致。
     */
    public static void setArrhythmiaSwitch(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("arrhythmiaSwitch", enabled).apply();
        noteWitness(context, "arrhythmiaSwitch", enabled);
    }
    public static boolean arrhythmiaSwitch(Context context) {
        return prefs(context).getBoolean("arrhythmiaSwitch", true);
    }

    /**
     * 睡眠呼吸暂停筛查开关；连接就绪时在能力清单之后下发 900300007/900300008。
     * 默认开：手环 9 的 TruSleep 4.0 睡眠呼吸暂停筛查本身是华为运动健康里的一次性开启项。
     */
    public static void setSleepApneaSwitch(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("sleepApneaSwitch", enabled).apply();
    }
    public static boolean sleepApneaSwitch(Context context) {
        return prefs(context).getBoolean("sleepApneaSwitch", true);
    }

    /** 最近一晚的睡眠呼吸暂停指标（来自 TruSleep 文件的 rdi / 打鼾频率）。 */
    public static void setSleepApnea(Context context, int rdi, int snore, long wakeMs) {
        prefs(context).edit()
                .putInt("apneaRdi", rdi)
                .putInt("apneaSnore", snore)
                .putLong("apneaAtMs", wakeMs)
                .apply();
    }
    public static int sleepApneaRdi(Context context) { return prefs(context).getInt("apneaRdi", -1); }
    public static int sleepApneaSnore(Context context) { return prefs(context).getInt("apneaSnore", -1); }
    public static long sleepApneaAtMs(Context context) { return prefs(context).getLong("apneaAtMs", 0); }

    /** Master switch for the live phone-alarm mirror, shown as a ColorOS switch row. */
    public static void setAlarmMirror(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("alarmMirror", enabled).apply();
    }
    public static boolean alarmMirror(Context context) {
        return prefs(context).getBoolean("alarmMirror", true);
    }

    /**
     * 闹钟自动同步频率（分钟）。0 = 关闭：不再周期核对，也不随系统闹钟变化自动同步，
     * 只保留连接建立时的一次性补发与「立即同步闹钟」手动按钮。1.3.3 起默认 60 分钟
     * （旧版 60 秒每次都要真实 BLE 读写一轮，是明显的耗电源）。
     */
    public static void setAlarmSyncIntervalMin(Context context, int minutes) {
        prefs(context).edit().putInt("alarmSyncIntervalMin", minutes).apply();
    }
    public static int alarmSyncIntervalMin(Context context) {
        return prefs(context).getInt("alarmSyncIntervalMin", 60);
    }

    /**
     * 时钟进程内 hook 推来的 ColorOS 闹钟快照（JSON：{"at":ms,"alarms":[{id,label,hour,minute,days,enabled}]}，
     * days 为逗号分隔的 Calendar 星期几 1=周日…7=周六，空 = 单次闹钟）。用于把
     * 工作日等周期规则映射到手环的重复位图，修「周期闹钟变成每天都响」。
     */
    public static void setClockAlarms(Context context, String json) {
        prefs(context).edit().putString("clockAlarms", json == null ? "" : json).apply();
    }
    public static String clockAlarms(Context context) {
        return prefs(context).getString("clockAlarms", "");
    }

    /** Last alarm list read from / written to the band (JSON text). */
    public static void setAlarms(Context context, String json) {
        prefs(context).edit().putString("alarms", json == null ? "" : json).apply();
    }
    public static String alarms(Context context) { return prefs(context).getString("alarms", ""); }

    /** Next alarm reported by ColorOS Clock, mirrored to band slot 1. */
    public static void setNextAlarm(Context context, String text) {
        prefs(context).edit().putString("nextAlarm", text == null ? "" : text).apply();
    }
    public static String nextAlarm(Context context) { return prefs(context).getString("nextAlarm", ""); }

    public static void setBandBattery(Context context, int level) {
        prefs(context).edit().putInt("bandBattery", level).apply();
    }
    public static int bandBattery(Context context) { return prefs(context).getInt("bandBattery", -1); }

    /** Optional: trigger phone DND + pause media when the band detects sleep. */
    public static void setSleepAutomation(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("sleepAutomation", enabled).apply();
    }
    public static boolean sleepAutomation(Context context) { return prefs(context).getBoolean("sleepAutomation", false); }

    /* ── 1.4.3 night guard：夜间保活看门狗的用户开关 ───────────────────── */

    /** 夜间保活（独立 Root 看门狗）开关；开启后由 NightGuard 以 root shell 常驻守护。 */
    public static void setNightGuard(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("nightGuard", enabled).apply();
    }
    public static boolean nightGuard(Context context) {
        return prefs(context).getBoolean("nightGuard", false);
    }

    /* ── 液态玻璃导航栏开关 ─────────────────────────────────────────── */

    /** 底部导航栏「液态玻璃」效果开关；关闭时回退到纯色半透明条。 */
    public static void setGlassNav(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("glassNav", enabled).apply();
    }
    public static boolean glassNav(Context context) {
        return prefs(context).getBoolean("glassNav", true);
    }

    /** 版本检测主动通知开关（默认开）。 */
    public static void setUpdateCheckEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("updateCheck", enabled).apply();
    }
    public static boolean updateCheckEnabled(Context context) {
        return prefs(context).getBoolean("updateCheck", true);
    }

    /** Optional: keep only the newest notification per app while the band is disconnected. */
    public static void setNotifyBuffer(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("notifyBuffer", enabled).apply();
    }
    public static boolean notifyBuffer(Context context) { return prefs(context).getBoolean("notifyBuffer", true); }

    /** Human-readable forecast status for the weather diagnostic row. */
    public static void setForecastInfo(Context context, String text) {
        prefs(context).edit().putString("forecastInfo", text == null ? "" : text).apply();
    }
    public static String forecastInfo(Context context) { return prefs(context).getString("forecastInfo", ""); }

    public static String device(Context context) {
        return prefs(context).getString("device", "");
    }
    public static int written(Context context) { return prefs(context).getInt("written", 0); }
    public static int duplicates(Context context) { return prefs(context).getInt("duplicates", 0); }
    public static int failed(Context context) { return prefs(context).getInt("failed", 0); }
    public static int samples(Context context) { return prefs(context).getInt("samples", 0); }
    public static int nights(Context context) { return prefs(context).getInt("nights", 0); }
    public static int pending(Context context) { return prefs(context).getInt("pending", 0); }
    public static long lastDataAt(Context context) { return prefs(context).getLong("lastDataAt", 0); }
    public static String stage(Context context) { return prefs(context).getString("stage", ""); }
    public static void setStage(Context context, String value) { prefs(context).edit().putString("stage", value == null ? "" : value).apply(); }
    public static String error(Context context) { return prefs(context).getString("error", ""); }
    public static void setError(Context context, String value) { prefs(context).edit().putString("error", value == null ? "" : value).apply(); }
    public static String headline(Context context) { return prefs(context).getString("headline", ""); }
    public static long metricsAt(Context context) { return prefs(context).getLong("metricsAt", 0); }

    /* ── 1.3.0: 外观与本机日志设置 ─────────────────────────────────────── */

    /** 0 = 跟随系统，1 = 亮色，2 = 暗色。默认跟随手机。 */
    public static void setThemeMode(Context context, int mode) {
        prefs(context).edit().putInt("themeMode", mode).apply();
    }
    public static int themeMode(Context context) { return prefs(context).getInt("themeMode", 0); }

    /** 顶部底色方案索引（见 MainActivity.HEADER_COLORS）。默认 0 = 经典蓝。 */
    public static void setHeaderColorIndex(Context context, int index) {
        prefs(context).edit().putInt("headerColorIndex", index).apply();
    }
    public static int headerColorIndex(Context context) {
        return prefs(context).getInt("headerColorIndex", 0);
    }

    /** 日志保留时长（小时）；0 = 永久保留。默认 24 小时。 */
    public static void setLogRetentionHours(Context context, int hours) {
        prefs(context).edit().putInt("logRetentionHours", hours).apply();
    }
    public static int logRetentionHours(Context context) {
        return prefs(context).getInt("logRetentionHours", 24);
    }
    public static long logRetentionMs(Context context) {
        int h = logRetentionHours(context);
        return h <= 0 ? Long.MAX_VALUE : h * 3_600_000L;
    }

    /** 确认数据已写入 OPPO 健康后，只保留最近 30 分钟日志。默认开启。 */
    public static void setLogAutoTrim(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("logAutoTrim", enabled).apply();
    }
    public static boolean logAutoTrim(Context context) {
        return prefs(context).getBoolean("logAutoTrim", true);
    }
}
