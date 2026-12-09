// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.hook;

import android.service.notification.StatusBarNotification;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.HookRuntime;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XC_MethodHook;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XposedBridge;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XposedHelpers;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps the live notice in place when the user swipes it away.
 *
 * <p>Since Android 14 {@code setOngoing(true)} only protects a notification on the lock screen and
 * from "clear all"; a swipe still removes it. SystemUI decides that on its own, in this order:
 * {@code DismissibilityCoordinator} asks {@code NotificationEntry.isDismissableForState(isLocked)},
 * which first asks {@code StatusBarNotification.isNonDismissable()} (the {@code FLAG_NO_DISMISS}
 * bit). The answer lands in {@code NotificationDismissibilityProviderImpl}'s key set, which is what
 * {@code ExpandableNotificationRow.canViewBeDismissed()} reads, and a false answer both limits the
 * swipe to 30% of the row width and snaps it back on release.</p>
 *
 * <p>So the cleanest insertion is a predicate: answer "not dismissable" for this one notification,
 * and every consumer — the dismissibility cache, the swipe, the row's fade — reaches the same
 * conclusion without any view being touched. Only when no predicate anchor exists does the hook fall
 * back to filtering the dismissal call, which is the "swipe it, watch it bounce back" shape.</p>
 *
 * <p>Only the bridge's own live notice is affected. The voice-assistant notification posts under the
 * same package with a different id and channel, and stays dismissable.</p>
 */
public final class SystemUiNoticeHook {
    /** The module posts the live notice from its own package. */
    static final String MODULE_PACKAGE = "io.github.huaweiband2oplus.bridge.oppo";
    /** The channel of the foreground notice; the voice assistant uses {@code band-voice-ai}. */
    static final String LIVE_CHANNEL = "band-live";
    /** {@code BandLiveService.NOTICE}. The voice assistant picks a clock-derived id instead. */
    static final int LIVE_ID = 7;

    private static final String SBN = "android.service.notification.StatusBarNotification";
    private static final String ENTRY =
            "com.android.systemui.statusbar.notification.collection.NotificationEntry";
    private static final String PROVIDER =
            "com.android.systemui.statusbar.notification.collection.provider.NotificationDismissibilityProviderImpl";
    private static final String COLLECTION =
            "com.android.systemui.statusbar.notification.collection.NotifCollection";
    private static final AtomicBoolean installed = new AtomicBoolean();

    private SystemUiNoticeHook() {}

    public static void install(ClassLoader loader) {
        if (loader == null || !installed.compareAndSet(false, true)) return;
        String anchors = installPredicates(loader);
        // Every predicate answers the same question, so installing them all is safe and covers a
        // build where one was inlined or renamed. The filter is the last resort: it lets the swipe
        // start and undoes it, so it only goes in when no predicate exists at all.
        if (anchors.isEmpty()) anchors = installDismissFilter(loader);
        if (anchors.isEmpty()) {
            HookRuntime.log("NOTICE_KEEP_UNAVAILABLE");
            return;
        }
        HookRuntime.log("NOTICE_KEEP_HOOKED anchor=" + anchors);
    }

    /**
     * The notice the user must not swipe away.
     *
     * <p>SystemUI keeps a light clone of the payload, so the channel may have been dropped while
     * the id survives. Either identifier naming this notice is enough, and the package still has to
     * match, so nothing outside the module is ever held back. The voice assistant posts under the
     * same package with a clock-derived id and the {@code band-voice-ai} channel.</p>
     */
    static boolean isLiveNotice(String packageName, int id, String channelId) {
        if (!MODULE_PACKAGE.equals(packageName)) return false;
        return id == LIVE_ID || LIVE_CHANNEL.equals(channelId);
    }

    private static boolean isLiveNotice(Object sbn) {
        if (!(sbn instanceof StatusBarNotification notification)) return false;
        android.app.Notification payload = notification.getNotification();
        return isLiveNotice(notification.getPackageName(), notification.getId(),
                payload == null ? null : payload.getChannelId());
    }

    /**
     * Installs every predicate that exists on this SystemUI.
     *
     * <p>They all answer the same question about the same row, so the answers agree and installing
     * more than one only adds resilience. The names moved between releases:
     * {@code isClearable} predates the dismissibility provider, {@code isDismissableForState} and
     * {@code isNonDismissable} arrived with Android 14, and the provider was keyed by the entry on
     * 14 but by the entry key on 16.</p>
     */
    private static String installPredicates(ClassLoader loader) {
        ArrayList<String> anchors = new ArrayList<>();
        // Reads "the user may dismiss this".
        if (hookEntry(loader, "isDismissableForState", 1)) anchors.add("isDismissableForState");
        // The cache those callers read; the argument is the entry or its key.
        if (hookProvider(loader)) anchors.add("dismissibilityProvider");
        // Reads "this must not be dismissed", so the answer is inverted.
        if (hookStatusBarNotification(loader, "isNonDismissable", true)) anchors.add("isNonDismissable");
        if (hookEntry(loader, "isDismissable", 0)) anchors.add("isDismissable");
        // Also reads "may be cleared".
        if (hookStatusBarNotification(loader, "isClearable", false)) anchors.add("isClearable");
        return String.join(",", anchors);
    }

    /**
     * @param answer what a positive match returns. Each anchor asks the question the other way
     *     round, so a fixed answer would invert the verdict on half of them.
     */
    private static boolean hookStatusBarNotification(ClassLoader loader, String name, boolean answer) {
        try {
            Class<?> type = XposedHelpers.findClass(SBN, loader);
            Method method = XposedHelpers.findMethodExact(type, name);
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (isLiveNotice(param.thisObject)) param.setResult(answer);
                }
            });
            return true;
        } catch (Throwable missing) {
            return false;
        }
    }

    /**
     * The entry-level predicates carry the {@code StatusBarNotification} in a field, so the same
     * package test works after one hop. {@code isDismissableForState} also takes the locked state.
     */
    private static boolean hookEntry(ClassLoader loader, String name, int arity) {
        try {
            Class<?> type = XposedHelpers.findClass(ENTRY, loader);
            Method method = null;
            for (Method candidate : type.getDeclaredMethods()) {
                if (!candidate.getName().equals(name)) continue;
                if (candidate.getParameterCount() != arity) continue;
                method = candidate;
                break;
            }
            if (method == null) return false;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (isLiveNotice(sbnOf(param.thisObject))) param.setResult(false);
                }
            });
            return true;
        } catch (Throwable missing) {
            return false;
        }
    }

    /** Android 16 keys the cache by the notification key; 14 passes the entry itself. */
    private static boolean hookProvider(ClassLoader loader) {
        try {
            Class<?> type = XposedHelpers.findClass(PROVIDER, loader);
            Method method = null;
            for (Method candidate : type.getDeclaredMethods()) {
                if (!candidate.getName().equals("isDismissable")) continue;
                if (candidate.getParameterCount() != 1) continue;
                method = candidate;
                break;
            }
            if (method == null) return false;
            boolean keyed = method.getParameterTypes()[0].equals(String.class);
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    boolean live = keyed
                            ? isLiveNoticeKey(param.args[0] instanceof String key ? key : null)
                            : isLiveNotice(sbnOf(param.args[0]));
                    if (live) param.setResult(false);
                }
            });
            return true;
        } catch (Throwable missing) {
            return false;
        }
    }

    /**
     * {@code userId|package|id|tag|uid}. The key carries no channel, so the id is the only handle on
     * this notice here; the voice assistant's clock-derived id never collides with it.
     */
    static boolean isLiveNoticeKey(String key) {
        if (key == null) return false;
        String[] parts = key.split("\\|");
        if (parts.length < 3 || !MODULE_PACKAGE.equals(parts[1])) return false;
        try {
            return Integer.parseInt(parts[2]) == LIVE_ID;
        } catch (NumberFormatException malformed) {
            return false;
        }
    }

    private static Object sbnOf(Object entry) {
        if (entry == null) return null;
        try {
            return XposedHelpers.callMethod(entry, "getSbn");
        } catch (Throwable unavailable) {
            return null;
        }
    }

    /**
     * Fallback for a SystemUI whose predicate names all moved: drop the entry from the list the
     * dismissal runs over. The row still starts to slide, then returns. Android 17 has a second
     * boolean argument on this method, so only the list parameter is required here.
     */
    private static String installDismissFilter(ClassLoader loader) {
        try {
            Class<?> collection = XposedHelpers.findClass(COLLECTION, loader);
            Method target = null;
            for (Method candidate : collection.getDeclaredMethods()) {
                if (!candidate.getName().equals("dismissNotifications")) continue;
                if (candidate.getParameterCount() < 1) continue;
                if (!List.class.isAssignableFrom(candidate.getParameterTypes()[0])) continue;
                target = candidate;
                break;
            }
            if (target == null) return null;
            XposedBridge.hookMethod(target, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (!(param.args[0] instanceof List<?> requested)) return;
                    ArrayList<Object> kept = new ArrayList<>(requested.size());
                    boolean dropped = false;
                    for (Object pair : requested) {
                        if (isLiveNotice(entryOfPair(pair))) dropped = true;
                        else kept.add(pair);
                    }
                    if (dropped) param.args[0] = kept;
                }
            });
            return "dismissNotifications";
        } catch (Throwable missing) {
            return null;
        }
    }

    /** Each element is a {@code Pair<NotificationEntry, DismissedByUserStats>}. */
    private static Object entryOfPair(Object pair) {
        if (pair == null) return null;
        try {
            return sbnOf(XposedHelpers.getObjectField(pair, "first"));
        } catch (Throwable unavailable) {
            return null;
        }
    }
}
