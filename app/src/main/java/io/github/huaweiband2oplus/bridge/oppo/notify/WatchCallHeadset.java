// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.notify;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import io.github.huaweiband2oplus.bridge.oppo.data.LocalPrefs;
import io.github.huaweiband2oplus.bridge.oppo.data.SessionLog;
import java.lang.reflect.Method;

/** Phone-side HFP gateway for watch-form devices. Bands never reach this. */
public final class WatchCallHeadset {
    private static final Object LOCK = new Object();
    private static Context app;
    private static BluetoothAdapter adapter;
    private static BluetoothHeadset headset;
    private static WatchCallRoute.Link wanted = WatchCallRoute.Link.NONE;
    private static boolean receiverRegistered;
    /** A profile-proxy request was accepted; its callback may still be outstanding. */
    private static boolean proxyRequested;
    /** The last (link, profile state, audio state) actually acted on. Stops the broadcast loop. */
    private static String lastFingerprint;

    private static final BluetoothProfile.ServiceListener listener = new BluetoothProfile.ServiceListener() {
        @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile != BluetoothProfile.HEADSET) return;
            synchronized (LOCK) {
                headset = (BluetoothHeadset) proxy;
                lastFingerprint = null;
                if (wanted == WatchCallRoute.Link.NONE) {
                    // The request was withdrawn while the proxy was being fetched, so drop it again
                    // instead of running a release pass nobody asked for.
                    dropProxyLocked();
                    return;
                }
                applyNow();
            }
        }

        @Override public void onServiceDisconnected(int profile) {
            if (profile != BluetoothProfile.HEADSET) return;
            synchronized (LOCK) {
                // The proxy is gone, so the handle cannot be closed. Allow a later request to rebuild it.
                headset = null;
                proxyRequested = false;
                lastFingerprint = null;
                unregisterReceiverLocked();
            }
        }
    };

    private static final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            synchronized (LOCK) { applyNow(); }
        }
    };

    private WatchCallHeadset() {}

    public static void apply(Context context, WatchCallRoute.Link link) {
        if (context == null || link == null) return;
        synchronized (LOCK) {
            Context application = context.getApplicationContext();
            app = application == null ? context : application;
            wanted = link;
            SessionLog.line(app, "CALL_HFP " + link);
            if (link == WatchCallRoute.Link.NONE) {
                // Releasing needs no permission: unregistering and closing the proxy must still
                // happen after the permission was revoked, or the guard would outlive it.
                releaseLocked();
                return;
            }
            if (app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) {
                SessionLog.line(app, "CALL_HFP denied");
                return;
            }
            ensureProxy();
            if (headset == null) return;
            // An explicit request always gets one attempt; only repeated broadcasts are deduplicated,
            // otherwise a retry for a later call would be skipped when the state looks unchanged.
            lastFingerprint = null;
            applyNow();
        }
    }

    /**
     * Hands the HFP device back and drops the proxy. Called when the live session ends, so a guard
     * left over from an older call cannot keep clearing the phone's active device. Idempotent.
     */
    public static void release(Context context) {
        synchronized (LOCK) {
            Context application = context == null ? null : context.getApplicationContext();
            if (application != null) app = application;
            if (app == null) return;
            if (wanted == WatchCallRoute.Link.NONE && !proxyRequested
                    && !receiverRegistered && headset == null) {
                return;
            }
            wanted = WatchCallRoute.Link.NONE;
            SessionLog.line(app, "CALL_HFP release");
            releaseLocked();
        }
    }

    private static void releaseLocked() {
        if (headset != null) {
            // The release pass must always act, even when wanted already read NONE.
            lastFingerprint = null;
            applyNow();
        }
        dropProxyLocked();
    }

    private static void ensureProxy() {
        if (app == null) return;
        if (adapter == null) {
            BluetoothManager manager = app.getSystemService(BluetoothManager.class);
            adapter = manager == null ? null : manager.getAdapter();
        }
        if (adapter == null || !adapter.isEnabled()) {
            SessionLog.line(app, "CALL_HFP unavailable");
            return;
        }
        registerReceiverLocked();
        if (headset != null || proxyRequested) return;
        proxyRequested = adapter.getProfileProxy(app, listener, BluetoothProfile.HEADSET);
        if (!proxyRequested) {
            SessionLog.line(app, "CALL_HFP unavailable");
            unregisterReceiverLocked();
        }
    }

    private static void registerReceiverLocked() {
        if (receiverRegistered || app == null) return;
        try {
            IntentFilter filter = new IntentFilter(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
            filter.addAction(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED);
            app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            receiverRegistered = true;
        } catch (RuntimeException rejected) {
            receiverRegistered = false;
        }
    }

    private static void unregisterReceiverLocked() {
        if (!receiverRegistered) return;
        receiverRegistered = false;
        if (app == null) return;
        try {
            app.unregisterReceiver(receiver);
        } catch (RuntimeException ignored) { /* Package teardown may have dropped it already. */ }
    }

    private static void dropProxyLocked() {
        unregisterReceiverLocked();
        BluetoothHeadset proxied = headset;
        headset = null;
        lastFingerprint = null;
        // A request may have been withdrawn before its callback arrived. In that case proxied is
        // null and proxyRequested stays true until onServiceConnected hands us a handle to close.
        if (proxied == null) return;
        proxyRequested = false;
        BluetoothAdapter current = adapter;
        if (current == null) return;
        try {
            current.closeProfileProxy(BluetoothProfile.HEADSET, proxied);
        } catch (RuntimeException ignored) { /* The bluetooth stack may already be gone. */ }
    }

    private static void applyNow() {
        if (app == null || headset == null) return;
        String mac = LocalPrefs.open(app, "band-state").getString("mac", "");
        if (mac == null || mac.isBlank()) {
            SessionLog.line(app, "CALL_HFP no-device");
            return;
        }
        BluetoothDevice device;
        try {
            if (adapter == null) {
                BluetoothManager manager = app.getSystemService(BluetoothManager.class);
                adapter = manager == null ? null : manager.getAdapter();
            }
            if (adapter == null) return;
            device = adapter.getRemoteDevice(mac);
        } catch (IllegalArgumentException bad) {
            SessionLog.line(app, "CALL_HFP no-device");
            return;
        }
        try {
            int state = headset.getConnectionState(device);
            boolean audio = headset.isAudioConnected(device);
            // Profile and audio broadcasts repeat the same state. Acting again would loop
            // back through connect() forever, so one pass per distinct state is enough.
            String fingerprint = wanted + "/" + state + "/" + audio;
            if (fingerprint.equals(lastFingerprint)) return;
            lastFingerprint = fingerprint;
            if (wanted == WatchCallRoute.Link.NONE) {
                String ownership = returnActiveDevice(mac);
                if (audio) invoke("disconnectAudio", new Class<?>[] {}, new Object[] {});
                SessionLog.line(app, "CALL_HFP audio=release state=" + state + " device=" + ownership);
                return;
            }
            if (state != BluetoothProfile.STATE_CONNECTED) {
                boolean started = Boolean.TRUE.equals(
                        invoke("connect", new Class<?>[] {BluetoothDevice.class}, new Object[] {device}));
                SessionLog.line(app, "CALL_HFP profile=" + started + " state=" + state);
                return;
            }
            invoke("setActiveDevice", new Class<?>[] {BluetoothDevice.class}, new Object[] {device});
            if (wanted == WatchCallRoute.Link.HANDSET && !audio) {
                boolean moved = Boolean.TRUE.equals(invoke("connectAudio", new Class<?>[] {}, new Object[] {}));
                SessionLog.line(app, "CALL_HFP audio=" + moved);
                return;
            }
            SessionLog.line(app, "CALL_HFP profile=up audio=" + audio);
        } catch (SecurityException denied) {
            SessionLog.line(app, "CALL_HFP denied");
        } catch (RuntimeException failure) {
            SessionLog.line(app, "CALL_HFP failed " + failure.getClass().getSimpleName());
        }
    }

    /**
     * Clears the active device only while it still points at this band. The check is on the
     * bluetooth stack rather than process state, so a restarted process still hands the device back.
     */
    private static String returnActiveDevice(String mac) {
        Object current = invoke("getActiveDevice", new Class<?>[] {}, new Object[] {});
        if (current instanceof BluetoothDevice active) {
            String address = active.getAddress();
            if (address != null && !address.equalsIgnoreCase(mac)) return "other";
        }
        invoke("setActiveDevice", new Class<?>[] {BluetoothDevice.class}, new Object[] {null});
        return "returned";
    }

    /** These gateway methods are hidden. The phone asks the watch to accept HFP, then moves SCO. */
    private static Object invoke(String name, Class<?>[] types, Object[] args) {
        try {
            Method method = BluetoothHeadset.class.getMethod(name, types);
            return method.invoke(headset, args);
        } catch (ReflectiveOperationException failure) {
            SessionLog.line(app, "CALL_HFP " + name + "-unavailable");
            return Boolean.FALSE;
        }
    }
}
