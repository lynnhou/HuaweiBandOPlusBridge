// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.integration;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import io.github.huaweiband2oplus.bridge.oppo.hook.ClockAlarmHook;
import io.github.huaweiband2oplus.bridge.oppo.protocol.BandAlarmCommand;
import io.github.huaweiband2oplus.bridge.oppo.service.BandLiveService;

/** Clock process to bridge. Only the OPPO clock uid may call. */
public final class PhoneAlarmProvider extends ContentProvider {
    private static android.os.Messenger replyTo;

    /** Band dismissed or snoozed. Calls the messenger the clock left when it started ringing. */
    public static void offer(int op, int id) {
        if (op != 1 && op != 2) return;
        android.os.Messenger reply = replyTo;
        replyTo = null;
        if (reply == null) return;
        android.os.Message message = android.os.Message.obtain();
        message.arg1 = op;
        message.arg2 = id;
        try {
            reply.send(message);
        } catch (android.os.RemoteException closed) {
            android.util.Log.i("OplusBandBridge", "CLOCK_ALARM_REPLY_DEAD");
        }
    }

    @Override public boolean onCreate() { return true; }


    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (!clockCaller()) return null;
        if ("status".equals(method)) {
            io.github.huaweiband2oplus.bridge.oppo.data.SessionLog.line(getContext(),
                    "CLOCK_HOOK " + (extras == null ? "" : extras.getString("hook", "")));
            Bundle status = new Bundle();
            status.putString("status", "QUEUED");
            return status;
        }
        // 1.3.3: the clock process pushes a snapshot of its alarm list (with repeat rules)
        // whenever the phone's next alarm changes; store it and trigger a mirror sync so
        // weekday alarms reach the band with the right repeat bitmap.
        if ("alarms".equals(method)) {
            String json = extras == null ? null : extras.getString("alarms");
            if (json != null && !json.isEmpty()) {
                long identity = Binder.clearCallingIdentity();
                try {
                    io.github.huaweiband2oplus.bridge.BridgePrefs.setClockAlarms(getContext(), json);
                    int count = 0;
                    try {
                        org.json.JSONArray list = new org.json.JSONObject(json).optJSONArray("alarms");
                        if (list != null) count = list.length();
                    } catch (org.json.JSONException ignored) { }
                    io.github.huaweiband2oplus.bridge.SyncLog.append(getContext(), "alarm",
                            "收到时钟闹钟快照（" + count + " 个）· 重复规则已记录");
                    // 监控关闭（仅手动）时不自动同步：快照存好，等用户点「立即同步闹钟」。
                    // 但实时映射开启时永远自动同步（事件驱动）。
                    boolean monitorOn = io.github.huaweiband2oplus.bridge.BridgePrefs
                            .alarmMirror(getContext())
                            || io.github.huaweiband2oplus.bridge.BridgePrefs
                                    .alarmSyncIntervalMin(getContext()) > 0;
                    if (monitorOn) {
                        io.github.huaweiband2oplus.bridge.AlarmBridge.syncNow(getContext());
                    }
                } finally {
                    Binder.restoreCallingIdentity(identity);
                }
            }
            Bundle done = new Bundle();
            done.putString("status", "QUEUED");
            return done;
        }
        if (extras == null) return null;
        android.os.Messenger reply = extras.getParcelable("reply", android.os.Messenger.class);
        if (reply != null) replyTo = reply;
        int op = extras.getInt("op", -1);
        int id = extras.getInt("id", -1);
        int alertTimeSec = extras.getInt("alertTimeSec", -1);
        String label = extras.getString("label");
        long identity = Binder.clearCallingIdentity();
        try {
            if (op == 0) io.github.huaweiband2oplus.bridge.oppo.notify.PhoneAlarmNotice.noteClockRing();
            if (io.github.huaweiband2oplus.bridge.oppo.notify.PhoneAlarmNotice.claim(op)) {
                io.github.huaweiband2oplus.bridge.oppo.data.SessionLog.line(getContext(),
                        "ALARM_PHONE op=" + op + " id=" + id);
                BandLiveService.sendSessionCommand(BandAlarmCommand.operation(op, id, alertTimeSec, label));
            }
            Bundle result = new Bundle();
            result.putString("status", "QUEUED");
            return result;
        } catch (IllegalArgumentException rejected) {
            return null;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private boolean clockCaller() {
        Context context = getContext();
        if (context == null) return false;
        String[] packages = context.getPackageManager().getPackagesForUid(Binder.getCallingUid());
        if (packages == null) return false;
        for (String name : packages) {
            if (ClockAlarmHook.CLOCK.equals(name)) return true;
        }
        return false;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        throw new SecurityException("PHONE_ALARM_IPC_ONLY");
    }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new SecurityException("PHONE_ALARM_IPC_ONLY"); }
    @Override public int delete(Uri uri, String selection, String[] args) {
        throw new SecurityException("PHONE_ALARM_IPC_ONLY");
    }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new SecurityException("PHONE_ALARM_IPC_ONLY");
    }
}
