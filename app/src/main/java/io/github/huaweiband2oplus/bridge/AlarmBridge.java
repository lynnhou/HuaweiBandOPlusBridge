package io.github.huaweiband2oplus.bridge;

import android.app.AlarmManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.bandbridge.core.BandSession;

/**
 * 手机 ↔ 手环闹钟互联（华为私有协议 0x08）。
 *
 * <p>手环有 5 个事件闹钟槽和 1 个智能（唤醒）闹钟；协议读写来自 Gadgetbridge 的
 * Huawei Alarms 服务。本类做两件事：</p>
 * <ol>
 *   <li>把 ColorOS 时钟的「下一个闹钟」镜像到手环的 1 号槽，手机改闹钟后自动同步；</li>
 *   <li>保存手环闹钟列表，供工具页手动编辑 / 读取 / 全量写入。</li>
 * </ol>
 *
 * <p> limitations：华为并没有公开「手环闹钟响时反控手机停止 / 延后」的报文，
 * 所以这里只做双向<b>读写</b>与手机→手环镜像，不宣称支持表端止闹反控。</p>
 */
public final class AlarmBridge {
    private static final String TAG = "HuaweiOplusBridge";
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "o2o-alarm"); t.setDaemon(true); return t;
    });
    private static volatile long lastSyncAt;
    private static volatile String lastAlarmSignature;

    private AlarmBridge() {}

    /**
     * 下一个系统闹钟，映射成手环事件闹钟 JSON。
     *
     * <p>repeat 位图语义（GB Huawei Alarms）：Mon=1, Tue=2, … Sun=64，**0 在手环端等于
     * 「每天响」**（1.3.3 实测：工作日闹钟写 0 后手环每天响）。因此这里绝不再写 0：</p>
     * <ul>
     *   <li>能在时钟闹钟快照里找到对应闹钟（小时:分钟匹配）→ 用它的星期规则映射位图
     *       （工作日闹钟 → 1+2+4+8+16=31，只在周一至周五响）；</li>
     *   <li>快照缺失 / 找不到 → 退化为只设触发日当天的位（只在那天响，比每天响正确得多）。</li>
     * </ul>
     */
    public static JSONObject systemNext(Context context) {
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return null;
            AlarmManager.AlarmClockInfo info = am.getNextAlarmClock();
            if (info == null) return null;
            long when = info.getTriggerTime();
            java.util.Calendar c = java.util.Calendar.getInstance();
            c.setTimeInMillis(when);
            int hour = c.get(java.util.Calendar.HOUR_OF_DAY);
            int minute = c.get(java.util.Calendar.MINUTE);
            int dow = c.get(java.util.Calendar.DAY_OF_WEEK);
            JSONObject o = new JSONObject();
            o.put("slot", 1);
            o.put("enabled", true);
            o.put("hour", hour);
            o.put("minute", minute);
            o.put("repeat", bandRepeatFor(context, hour, minute, dow));
            o.put("name", "手机闹钟");
            o.put("when", new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(when));
            return o;
        } catch (Throwable failure) {
            Log.w(TAG, "next alarm unavailable: " + failure);
            return null;
        }
    }

    /** Calendar 星期几（1=周日…7=周六）→ 手环重复位（Mon=1…Sun=64）。 */
    static int bandBit(int calendarDow) {
        return calendarDow == java.util.Calendar.SUNDAY ? 64 : 1 << (calendarDow - java.util.Calendar.MONDAY);
    }

    /**
     * 在时钟闹钟快照里找与下一个触发时刻同小时:分钟的闹钟，用它的星期规则算位图。
     * 优先取「星期集合包含触发日」的；都不含（单次）则取第一个匹配；没有快照则
     * 只设触发日当天的位。
     */
    private static int bandRepeatFor(Context context, int hour, int minute, int triggerDow) {
        org.json.JSONArray alarms = null;
        try {
            JSONObject snapshot = parse(BridgePrefs.clockAlarms(context));
            if (snapshot != null) alarms = snapshot.optJSONArray("alarms");
        } catch (Throwable ignored) { }
        int fallback = bandBit(triggerDow);
        if (alarms == null) return fallback;
        int matchWithDay = 0, matchAny = 0;
        for (int i = 0; i < alarms.length(); i++) {
            JSONObject a = alarms.optJSONObject(i);
            if (a == null || !a.optBoolean("enabled", true)) continue;
            if (a.optInt("hour", -1) != hour || a.optInt("minute", -1) != minute) continue;
            java.util.List<Integer> days = parseDays(a.optString("days", ""));
            // 位序自校准：时钟进程按 bit0=周一 解析；如果触发日不在集合里而原始整数
            // 在场，用 bit0=周日 再解释一次——「下一个触发的日子必须在重复集合里」这一
            // 事实可以消除两种位序的歧义（工作日闹钟：Mon-first=31，Sun-first=62）。
            int daysRaw = a.optInt("daysRaw", -1);
            if (!days.isEmpty() && !days.contains(triggerDow) && daysRaw >= 0) {
                java.util.List<Integer> alt = rawDaysSunFirst(daysRaw);
                if (alt.contains(triggerDow)) days = alt;
            }
            int mask = daysToRepeat(days);
            if (days.contains(triggerDow)) {
                matchWithDay = mask;
                break;
            }
            if (matchAny == 0 && mask > 0) matchAny = mask;
        }
        if (matchWithDay > 0) return matchWithDay;
        if (matchAny > 0) return matchAny;
        return fallback;               // 无匹配 / 单次闹钟：只设触发日当天的位
    }

    /** "2,3,4,5,6"（Calendar 星期几）→ 手环位图；空集合返回 0（视为单次）。 */
    private static int daysToRepeat(java.util.List<Integer> days) {
        int mask = 0;
        for (int d : days) mask |= bandBit(d);
        return mask;
    }

    /** 原始天数整数按 bit0=周日 解释 → Calendar 星期几集合。 */
    private static java.util.List<Integer> rawDaysSunFirst(int raw) {
        java.util.List<Integer> out = new java.util.ArrayList<>();
        for (int i = 0; i < 7; i++) {
            if ((raw & (1 << i)) == 0) continue;
            out.add(i == 0 ? java.util.Calendar.SUNDAY : java.util.Calendar.MONDAY + i - 1);
        }
        return out;
    }

    private static java.util.List<Integer> parseDays(String days) {
        java.util.List<Integer> out = new java.util.ArrayList<>();
        if (days == null) return out;
        for (String part : days.split(",")) {
            try {
                int v = Integer.parseInt(part.trim());
                if (v >= java.util.Calendar.SUNDAY && v <= java.util.Calendar.SATURDAY) out.add(v);
            } catch (NumberFormatException ignored) { }
        }
        return out;
    }

    /**
     * A real change to the phone's alarms: write to the band immediately, bypassing the
     * interval dedupe entirely.
     */
    public static void syncNow(Context context) {
        lastSyncAt = System.currentTimeMillis();
        doSync(context, true);
    }

    /**
     * Periodic mirror check. 1.3.3: interval is user-configurable (default 60 min; 0 = off),
     * and a pass whose alarm signature is unchanged costs ZERO BLE traffic — the old code
     * did a full 0x08 read round-trip on every 60 s pass even when nothing changed.
     */
    public static void syncAsync(Context context) {
        doSync(context, false);
    }

    private static void doSync(Context context, boolean force) {
        Context app = context.getApplicationContext();
        if (!BridgePrefs.alarmMirror(app)) return;   // user turned the live mirror off
        int intervalMin = BridgePrefs.alarmSyncIntervalMin(app);
        if (!force) {
            if (intervalMin <= 0) return;            // monitoring off: manual sync only
            if (System.currentTimeMillis() - lastSyncAt < intervalMin * 60_000L) return;
        }
        lastSyncAt = System.currentTimeMillis();
        IO.execute(() -> {
            BandSession session = BandSyncService.session();
            if (session == null || !session.isReady()) return;
            try {
                JSONObject next = systemNext(app);
                String signature = next == null ? "none"
                        : next.optInt("hour") + ":" + next.optInt("minute") + ":" + next.optInt("repeat");
                boolean changed = !signature.equals(lastAlarmSignature);
                lastAlarmSignature = signature;
                // Unchanged + not forced: nothing to write. Return BEFORE touching BLE so the
                // periodic check is free (the band list is only read when a write may happen).
                if (!force && !changed) return;
                JSONObject cached = parse(BridgePrefs.alarms(app));
                // Re-read the band list so we never clobber the user's other hand-set alarms.
                JSONObject fromBand = session.readAlarms();
                if (fromBand != null) {
                    cached = fromBand;
                    BridgePrefs.setAlarms(app, fromBand.toString());
                }
                JSONArray events = cached == null ? new JSONArray() : cached.optJSONArray("events");
                if (events == null) events = new JSONArray();
                if (next != null) {
                    boolean found = false;
                    for (int i = 0; i < events.length(); i++) {
                        JSONObject e = events.optJSONObject(i);
                        if (e != null && e.optInt("slot") == 1) {
                            events.put(i, next);
                            found = true;
                            break;
                        }
                    }
                    if (!found && events.length() < 5) events.put(next);
                    BridgePrefs.setNextAlarm(app, next.optString("when"));
                } else {
                    BridgePrefs.setNextAlarm(app, "系统暂无闹钟");
                    for (int i = 0; i < events.length(); i++) {
                        JSONObject e = events.optJSONObject(i);
                        if (e != null && e.optInt("slot") == 1
                                && "手机闹钟".equals(e.optString("name"))) {
                            e.put("enabled", false);
                        }
                    }
                }
                if (session.writeAlarms(events, cached == null ? null : cached.optJSONObject("smart"))) {
                    BridgePrefs.setAlarms(app, eventsWrapped(events, cached).toString());
                    SyncLog.append(app, "alarm", (force ? "手机闹钟变化 · " : "定时核对 · ")
                            + "已把「" + BridgePrefs.nextAlarm(app) + "」写入手环 1 号槽（重复规则："
                            + describeRepeat(next == null ? 0 : next.optInt("repeat")) + "）");
                    Log.i(TAG, "alarm mirrored to band (force=" + force + ")");
                }
            } catch (JSONException failure) {
                Log.w(TAG, "alarm merge failed: " + failure);
            }
        });
    }

    /** 手环重复位图 → 人话，用于同步日志。 */
    private static String describeRepeat(int mask) {
        if (mask <= 0) return "关闭";
        if (mask == 127) return "每天";
        String[] names = {"周一", "周二", "周三", "周四", "周五", "周六", "周日"};
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 7; i++) {
            if ((mask & (1 << i)) != 0) {
                if (sb.length() > 0) sb.append('、');
                sb.append(names[i]);
            }
        }
        return sb.toString();
    }

    /** System clock changed (an alarm was created / edited / cancelled): mirror at once. */
    public static final class AlarmChangedReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent != null && AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED.equals(intent.getAction())) {
                syncNow(context.getApplicationContext());
            }
        }
    }

    /** Register the live alarm-change listener in a foreground service. Idempotent.
     *  1.3.3: the receiver must stay registered while EITHER the realtime mirror is on
     *  (event-driven sync) OR the cadence is non-zero (periodic passes). */
    private static volatile AlarmChangedReceiver registered;
    public static void register(Context context) {
        if (!BridgePrefs.alarmMirror(context) && BridgePrefs.alarmSyncIntervalMin(context) <= 0) return;
        registerReceiver(context);
    }

    private static void registerReceiver(Context context) {
        if (registered != null) return;
        Context app = context.getApplicationContext();
        AlarmChangedReceiver r = new AlarmChangedReceiver();
        IntentFilter f = new IntentFilter(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                app.registerReceiver(r, f);
            }
            registered = r;
        } catch (Throwable t) { Log.w(TAG, "alarm receiver register failed: " + t); }
    }

    /** Re-apply the monitoring mode after the user changes the mirror / interval. */
    public static void applyMonitorMode(Context context) {
        boolean active = BridgePrefs.alarmMirror(context) || BridgePrefs.alarmSyncIntervalMin(context) > 0;
        if (active) {
            registerReceiver(context);
            syncNow(context);
        } else {
            unregister(context);
        }
    }

    public static void unregister(Context context) {
        AlarmChangedReceiver r = registered;
        if (r == null) return;
        registered = null;
        try { context.getApplicationContext().unregisterReceiver(r); } catch (Throwable ignored) { }
    }

    /** Called from the tools dialog; blocking, so the caller must already be off the UI thread. */
    public static Result read(Context context) {
        BandSession s = BandSyncService.session();
        if (s == null || !s.isReady()) return new Result(false, "手环未连接");
        JSONObject data = s.readAlarms();
        if (data == null) return new Result(false, "读取超时或手环不支持 0x08 服务");
        BridgePrefs.setAlarms(context, data.toString());
        return new Result(true, "已读取手环闹钟");
    }

    /** Write the full list kept in BridgePrefs. */
    public static Result write(Context context, String json) {
        BandSession s = BandSyncService.session();
        if (s == null || !s.isReady()) return new Result(false, "手环未连接");
        JSONObject data = parse(json);
        if (data == null) return new Result(false, "闹钟数据格式不正确");
        JSONArray events = data.optJSONArray("events");
        if (events == null) return new Result(false, "缺少事件闹钟列表");
        int n = Math.min(events.length(), 5);
        if (!s.writeAlarms(events, data.optJSONObject("smart")))
            return new Result(false, "写入失败，请确认手环仍在连接");
        BridgePrefs.setAlarms(context, data.toString());
        lastSyncAt = System.currentTimeMillis();
        return new Result(true, "已写入 " + n + " 个闹钟");
    }

    /** Build a default 5-slot editor payload. */
    public static String defaults() {
        try {
            JSONObject out = new JSONObject();
            JSONArray events = new JSONArray();
            for (int i = 1; i <= 5; i++) {
                events.put(new JSONObject()
                        .put("slot", i).put("enabled", false)
                        .put("hour", 7).put("minute", 0).put("repeat", 0)
                        .put("name", "闹钟 " + i));
            }
            out.put("events", events);
            out.put("smart", new JSONObject().put("enabled", false)
                    .put("hour", 7).put("minute", 0).put("repeat", 127).put("aheadMinutes", 0));
            return out.toString();
        } catch (Throwable ignored) { return "{}"; }
    }

    public static final class Result {
        public final boolean ok;
        public final String message;
        Result(boolean ok, String message) { this.ok = ok; this.message = message; }
    }

    private static JSONObject parse(String json) {
        try { return json == null || json.isEmpty() ? null : new JSONObject(json); }
        catch (Throwable ignored) { return null; }
    }

    private static JSONObject eventsWrapped(JSONArray events, JSONObject old) {
        JSONObject out = new JSONObject();
        try {
            out.put("events", events);
            if (old != null && old.has("smart")) out.put("smart", old.get("smart"));
        } catch (Throwable ignored) { }
        return out;
    }
}
