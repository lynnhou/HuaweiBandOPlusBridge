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
    // Heartbeat dedupe only. A real system-alarm change always bypasses it (syncNow),
    // so a newly created/edited/cancelled clock alarm reaches the band within a second.
    private static final long SYNC_INTERVAL_MS = 60_000L;
    private static volatile long lastSyncAt;
    private static volatile String lastAlarmSignature;

    private AlarmBridge() {}

    /** Next alarm reported by the system clock, as a band event-alarm JSON object. */
    public static JSONObject systemNext(Context context) {
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return null;
            AlarmManager.AlarmClockInfo info = am.getNextAlarmClock();
            if (info == null) return null;
            long when = info.getTriggerTime();
            java.util.Calendar c = java.util.Calendar.getInstance();
            c.setTimeInMillis(when);
            JSONObject o = new JSONObject();
            o.put("slot", 1);
            o.put("enabled", true);
            o.put("hour", c.get(java.util.Calendar.HOUR_OF_DAY));
            o.put("minute", c.get(java.util.Calendar.MINUTE));
            o.put("repeat", 0);
            o.put("name", "手机闹钟");
            o.put("when", new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(when));
            return o;
        } catch (Throwable failure) {
            Log.w(TAG, "next alarm unavailable: " + failure);
            return null;
        }
    }

    /**
     * A real change to the phone's alarms: write to the band immediately, bypassing the
     * heartbeat dedupe entirely. This is what makes "create an alarm → it appears on the
     * band" feel instant instead of waiting for the next 15-minute poll.
     */
    public static void syncNow(Context context) {
        lastSyncAt = 0;
        doSync(context, true);
    }

    /** Heartbeat mirror: cheap dedupe so we don't hammer the 0x08 service every 20 s. */
    public static void syncAsync(Context context) {
        if (System.currentTimeMillis() - lastSyncAt < SYNC_INTERVAL_MS) return;
        doSync(context, false);
    }

    private static void doSync(Context context, boolean force) {
        if (!force && System.currentTimeMillis() - lastSyncAt < SYNC_INTERVAL_MS) return;
        lastSyncAt = System.currentTimeMillis();
        Context app = context.getApplicationContext();
        if (!BridgePrefs.alarmMirror(app)) return;   // user turned the live mirror off
        IO.execute(() -> {
            BandSession session = BandSyncService.session();
            if (session == null || !session.isReady()) return;
            JSONObject cached = parse(BridgePrefs.alarms(app));
            // On a real phone-alarm change we still re-read the band list so we never
            // clobber the user's other hand-set band alarms.
            JSONObject fromBand = session.readAlarms();
            if (fromBand != null) {
                cached = fromBand;
                BridgePrefs.setAlarms(app, fromBand.toString());
            }
            JSONArray events = cached == null ? new JSONArray() : cached.optJSONArray("events");
            if (events == null) events = new JSONArray();
            try {
                JSONObject next = systemNext(app);
                String signature = next == null ? "none"
                        : next.optInt("hour") + ":" + next.optInt("minute") + ":" + next.optInt("repeat");
                boolean changed = !signature.equals(lastAlarmSignature);
                lastAlarmSignature = signature;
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
                // Even when the signature is unchanged, an explicit "sync now" re-writes so a
                // freshly (re)connected band always receives the current phone alarm.
                if (!force && !changed) return;
            } catch (JSONException failure) {
                Log.w(TAG, "alarm merge failed: " + failure);
            }
            if (session.writeAlarms(events, cached == null ? null : cached.optJSONObject("smart"))) {
                BridgePrefs.setAlarms(app, eventsWrapped(events, cached).toString());
                SyncLog.append(app, "alarm", (force ? "手机闹钟变化 · " : "定时核对 · ")
                        + "已把「" + BridgePrefs.nextAlarm(app) + "」写入手环 1 号槽");
                Log.i(TAG, "alarm mirrored to band (force=" + force + ")");
            }
        });
    }

    /** System clock changed (an alarm was created / edited / cancelled): mirror at once. */
    public static final class AlarmChangedReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent != null && AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED.equals(intent.getAction())) {
                syncNow(context.getApplicationContext());
            }
        }
    }

    /** Register the live alarm-change listener in a foreground service. Idempotent. */
    private static volatile AlarmChangedReceiver registered;
    public static void register(Context context) {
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
