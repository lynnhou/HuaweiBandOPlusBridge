package io.github.lynnhou.bridge;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.bandbridge.core.proto.packets.Notifications;

/** System notifications -> Huawei band. Enable via Settings > Notification access. */
public final class BridgeNotificationListener extends NotificationListenerService {
    private static final String TAG = "HuaweiOplusBridge";
    private static final int MAX_TEXT = 180;
    private static final long BURST_MS = 5_000L;
    private static final long BUFFER_TTL_MS = 60_000L;
    private static final int BUFFER_MAX = 5;

    private static final Map<String, Long> lastAt = new LinkedHashMap<>();
    private static final Map<String, Meta> forwarded = new LinkedHashMap<>();
    private static final Map<String, Pending> buffer = new LinkedHashMap<>();

    /** Pending notification keys to cancel when the band dismisses them (band → phone sync). */
    private static final Map<String, Long> pendingCancels = new LinkedHashMap<>();

    /**
     * Notification keys we cancelled on the phone because the band dismissed them.
     * When onNotificationRemoved fires for these, we must NOT forward the removal
     * back to the band — that would create an infinite loop:
     * band dismiss → phone cancel → onNotificationRemoved → send removeNotification
     * to band → band dismiss again → ...
     */
    private static final java.util.Set<String> skipForward = java.util.Collections.newSetFromMap(new LinkedHashMap<>());

    private CancelReceiver cancelReceiver;

    private static final class Meta {
        final String app, key, channel, category;
        final byte type;
        final int id;
        Meta(String app, byte type, String key, int id, String channel, String category) {
            this.app = app; this.type = type; this.key = key;
            this.id = id; this.channel = channel; this.category = category;
        }
    }

    private static final class Pending {
        final String app, title, body;
        final byte type;
        final int id;
        final String key, channel, category;
        final long at;
        Pending(String app, String title, String body, byte type, int id,
                String key, String channel, String category) {
            this.app = app; this.title = title; this.body = body; this.type = type;
            this.id = id; this.key = key; this.channel = channel; this.category = category;
            this.at = System.currentTimeMillis();
        }
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        // An enabled notification listener is the only component a ROM lets read active
        // media sessions. Attach the phone <-> band music bridge here.
        PhoneMediaBridge.attach(this);
        flushBuffer();
        registerCancelReceiver();
        flushPendingCancels();
    }

    @Override
    public void onListenerDisconnected() {
        PhoneMediaBridge.detach();
        if (cancelReceiver != null) {
            try { unregisterReceiver(cancelReceiver); } catch (Throwable ignored) { }
            cancelReceiver = null;
        }
        super.onListenerDisconnected();
    }

    /** Receives "band dismissed a notification" broadcasts from BandSyncService and cancels the system notification. */
    private void registerCancelReceiver() {
        if (cancelReceiver != null) return;
        CancelReceiver receiver = new CancelReceiver();
        IntentFilter filter = new IntentFilter("io.github.lynnhou.bridge.CANCEL_NOTIFICATION");
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(receiver, filter);
            }
            cancelReceiver = receiver;
        } catch (Throwable t) {
            Log.w(TAG, "cancel receiver register failed: " + t);
        }
    }

    /** Cancel any pending notification keys that were queued while the listener was disconnected. */
    private void flushPendingCancels() {
        if (pendingCancels.isEmpty()) return;
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Long> entry : pendingCancels.entrySet()) {
            if (now - entry.getValue() > 30_000L) continue;  // drop stale cancels older than 30 s
            try { cancelNotification(entry.getKey()); } catch (Throwable ignored) { }
        }
        pendingCancels.clear();
    }

    private final class CancelReceiver extends android.content.BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!"io.github.lynnhou.bridge.CANCEL_NOTIFICATION".equals(intent.getAction())) return;
            String key = intent.getStringExtra("key");
            int id = intent.getIntExtra("id", 0);
            String app = intent.getStringExtra("app");
            String category = intent.getStringExtra("category");
            if (key != null && !key.isEmpty()) {
                // Mark this key so onNotificationRemoved knows not to forward back to the band.
                skipForward.add(key);
                try { cancelNotification(key); } catch (Throwable ignored) { }
                forwarded.remove(key);
            } else {
                // Key is empty (e.g. call state change from band): look up the forwarded map
                // by app name / category / id to find the actual Android notification key.
                String foundKey = null;
                for (Map.Entry<String, Meta> entry : forwarded.entrySet()) {
                    Meta m = entry.getValue();
                    if (app != null && !app.isEmpty() && !app.equals(m.app)) continue;
                    if (category != null && !category.isEmpty() && !category.equals(m.category)) continue;
                    if (id != 0 && id != m.id) continue;
                    foundKey = entry.getKey();
                    break;
                }
                if (foundKey != null) {
                    try { cancelNotification(foundKey); } catch (Throwable ignored) { }
                    forwarded.remove(foundKey);
                } else if (id != 0) {
                    // Last resort: cancel by id
                    try {
                        android.app.NotificationManager nm = (android.app.NotificationManager)
                                getSystemService(Context.NOTIFICATION_SERVICE);
                        if (nm != null) nm.cancel(id);
                    } catch (Throwable ignored) { }
                }
            }
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        try {
            Notification n = sbn.getNotification();
            if (n == null) return;
            if (sbn.getPackageName().equals(getPackageName())) return;
            Bundle extras = n.extras;
            if (extras == null) return;
            // Media players post an ongoing transport notification. Even when a ROM denies
            // getActiveSessions(), its title still gives the band a usable track name.
            if (Notification.CATEGORY_TRANSPORT.equals(n.category)
                    || extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) {
                String track = text(extras.getCharSequence(Notification.EXTRA_TITLE));
                String sub = text(extras.getCharSequence(Notification.EXTRA_TEXT));
                if (sub.isEmpty()) sub = text(extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
                PhoneMediaBridge.onMediaNotification(this, track, sub);
                return;
            }
            if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
            String pkg = sbn.getPackageName();
            String title = text(extras.getCharSequence(Notification.EXTRA_TITLE));
            String body = text(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
            if (body.isEmpty()) body = text(extras.getCharSequence(Notification.EXTRA_TEXT));
            if (title.isEmpty() && body.isEmpty()) {
                // Don't skip alarm notifications — they need to be forwarded so they can
                // be removed from the band when dismissed on the phone.
                if (pkg == null || (!pkg.contains("alarmclock") && !pkg.contains("clock"))) return;
            }
            if (title.length() > MAX_TEXT) title = title.substring(0, MAX_TEXT);
            if (body.length() > MAX_TEXT) body = body.substring(0, MAX_TEXT);

            String app = labelFor(pkg);
            byte type = typeFor(pkg, n.category);
            long now = System.currentTimeMillis();
            Long prev = lastAt.get(pkg);
            if (prev != null && now - prev < BURST_MS) return;   // same-app burst cooldown
            lastAt.put(pkg, now);

            // DND / Zen / focus mode: only critical call + SMS get through, everything else
            // is intentionally silent (no band vibration). This is the phone-side policy;
            // the band has no "silent" notification type in its private protocol.
            if (isDnd() && type != Notifications.NotificationType.call
                    && type != Notifications.NotificationType.sms) return;

            int id = sbn.getId();
            String key = sbn.getKey();
            String channel = text(n.getChannelId());
            String category = n.category == null ? "" : n.category;
            boolean ok = BandSyncService.pushNotification(app, title, body, type,
                    id, key, channel, category);
            if (ok) {
                forwarded.put(key, new Meta(app, type, key, id, channel, category));
            } else if (BridgePrefs.notifyBuffer(this)) {
                buffer.put(pkg, new Pending(app, title, body, type, id, key, channel, category));
                while (buffer.size() > BUFFER_MAX) buffer.remove(buffer.keySet().iterator().next());
            }
        } catch (Throwable failure) {
            Log.w(TAG, "notification forward failed: " + failure);
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null) return;
        String key = sbn.getKey();
        // If we cancelled this notification because the band dismissed it, do NOT
        // forward the removal back to the band — that would create an infinite loop.
        if (skipForward.remove(key)) return;
        boolean isAlarm = sbn.getPackageName() != null
                && (sbn.getPackageName().contains("alarmclock")
                    || sbn.getPackageName().contains("clock"));
        Meta m = forwarded.remove(key);
        if (m != null) {
            try {
                BandSyncService.removeNotification(m.type, m.app, m.key, m.id, m.channel, m.category);
            } catch (Throwable ignored) { }
            // If this was an alarm notification, stop the band's ringing alarm and
            // re-send the alarm list so future alarms still work.
            if (isAlarm) {
                try { BandSyncService.stopAlarmRinging(); } catch (Throwable ignored) { }
            }
            return;
        }
        // Fallback: the notification may not have been in `forwarded` (posted before the
        // listener connected, or filtered out by DND / burst cooldown). Still tell the band
        // to stop showing it — we have enough info from the StatusBarNotification itself.
        try {
            String pkg = sbn.getPackageName();
            if (pkg == null || pkg.equals(getPackageName())) return;
            Notification n = sbn.getNotification();
            if (n == null) return;
            String app = labelFor(pkg);
            byte type = typeFor(pkg, n.category);
            int id = sbn.getId();
            String channel = text(n.getChannelId());
            String category = n.category == null ? "" : n.category;
            BandSyncService.removeNotification(type, app, key, id, channel, category);
            if (isAlarm) {
                try { BandSyncService.stopAlarmRinging(); } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
    }

    /** Called by the service when the BLE link comes back: replay only the newest per app. */
    public static void flushBuffer() {
        if (buffer.isEmpty() || !BandSyncService.isConnected()) return;
        long now = System.currentTimeMillis();
        List<Pending> pending = new ArrayList<>(buffer.values());
        buffer.clear();
        for (Pending p : pending) {
            if (now - p.at > BUFFER_TTL_MS) continue;
            if (BandSyncService.pushNotification(p.app, p.title, p.body, p.type,
                    p.id, p.key, p.channel, p.category)) {
                forwarded.put(p.key, new Meta(p.app, p.type, p.key, p.id, p.channel, p.category));
            }
        }
    }

    private boolean isDnd() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            return nm != null && nm.isNotificationPolicyAccessGranted()
                    && nm.getCurrentInterruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL;
        } catch (Throwable ignored) { return false; }
    }

    private static String text(CharSequence value) {
        return value == null ? "" : value.toString().trim();
    }

    private static String labelFor(String pkg) {
        if (pkg.contains("wechat") || pkg.contains("tencent.mm")) return "微信";
        if (pkg.contains("qq") || pkg.contains("tencent.mobileqq")) return "QQ";
        if (pkg.contains("mms") || pkg.contains("sms")) return "短信";
        if (pkg.contains("dialer") || pkg.contains("telecom")) return "电话";
        if (pkg.contains("mail")) return "邮件";
        return "手机通知";
    }

    private static byte typeFor(String pkg, String category) {
        if (pkg.contains("wechat") || pkg.contains("tencent.mm"))
            return Notifications.NotificationType.weChat;
        if (pkg.contains("mobileqq") || pkg.contains("qq"))
            return Notifications.NotificationType.qq;
        if (pkg.contains("mms") || pkg.contains("sms"))
            return Notifications.NotificationType.sms;
        if (Notification.CATEGORY_CALL.equals(category) || pkg.contains("dialer"))
            return Notifications.NotificationType.call;
        if (Notification.CATEGORY_EMAIL.equals(category) || pkg.contains("mail"))
            return Notifications.NotificationType.email;
        return Notifications.NotificationType.generic;
    }
}
