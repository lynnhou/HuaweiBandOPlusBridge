package io.github.huaweiband2oplus.bridge;

import android.app.Notification;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

/** System notifications -> Huawei band. Enable via Settings > Notification access. */
public final class BridgeNotificationListener extends NotificationListenerService {
    private static final String TAG = "HuaweiOplusBridge";
    private static final int MAX_TEXT = 180;
    private static volatile String lastKey = "";
    private static volatile long lastAtMs;

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        // An enabled notification listener is the only component a ROM lets read active
        // media sessions. Attach the phone <-> band music bridge here.
        PhoneMediaBridge.attach(this);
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
            if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0
                    || (n.flags & Notification.FLAG_ONGOING_EVENT) != 0) return;
            String title = text(extras.getCharSequence(Notification.EXTRA_TITLE));
            String body = text(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
            if (body.isEmpty()) body = text(extras.getCharSequence(Notification.EXTRA_TEXT));
            if (title.isEmpty() && body.isEmpty()) return;
            if (title.length() > MAX_TEXT) title = title.substring(0, MAX_TEXT);
            if (body.length() > MAX_TEXT) body = body.substring(0, MAX_TEXT);

            String app = labelFor(sbn.getPackageName());
            String key = sbn.getPackageName() + "|" + title + "|" + body;
            long now = System.currentTimeMillis();
            if (key.equals(lastKey) && now - lastAtMs < 4000L) return;
            lastKey = key;
            lastAtMs = now;

            byte type = typeFor(sbn.getPackageName(), n.category);
            BandSyncService.pushNotification(app, title, body, type);
        } catch (Throwable failure) {
            Log.w(TAG, "notification forward failed: " + failure);
        }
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
            return io.github.bandbridge.core.proto.packets.Notifications.NotificationType.weChat;
        if (pkg.contains("mobileqq") || pkg.contains("qq"))
            return io.github.bandbridge.core.proto.packets.Notifications.NotificationType.qq;
        if (pkg.contains("mms") || pkg.contains("sms"))
            return io.github.bandbridge.core.proto.packets.Notifications.NotificationType.sms;
        if (Notification.CATEGORY_CALL.equals(category) || pkg.contains("dialer"))
            return io.github.bandbridge.core.proto.packets.Notifications.NotificationType.call;
        if (Notification.CATEGORY_EMAIL.equals(category) || pkg.contains("mail"))
            return io.github.bandbridge.core.proto.packets.Notifications.NotificationType.email;
        return io.github.bandbridge.core.proto.packets.Notifications.NotificationType.generic;
    }
}
