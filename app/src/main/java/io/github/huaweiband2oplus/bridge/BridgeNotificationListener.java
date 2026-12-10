package io.github.huaweiband2oplus.bridge;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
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
    }

    @Override
    public void onListenerDisconnected() {
        PhoneMediaBridge.detach();
        super.onListenerDisconnected();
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
            String title = text(extras.getCharSequence(Notification.EXTRA_TITLE));
            String body = text(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
            if (body.isEmpty()) body = text(extras.getCharSequence(Notification.EXTRA_TEXT));
            if (title.isEmpty() && body.isEmpty()) return;
            if (title.length() > MAX_TEXT) title = title.substring(0, MAX_TEXT);
            if (body.length() > MAX_TEXT) body = body.substring(0, MAX_TEXT);

            String pkg = sbn.getPackageName();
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
            String channel = text(sbn.getChannelId());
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
        Meta m = forwarded.remove(sbn.getKey());
        if (m == null) return;
        try {
            BandSyncService.removeNotification(m.type, m.app, m.key, m.id, m.channel, m.category);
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
