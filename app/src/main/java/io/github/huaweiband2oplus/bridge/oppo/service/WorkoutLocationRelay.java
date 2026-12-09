// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.service;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import io.github.huaweiband2oplus.bridge.oppo.data.SessionLog;
import io.github.huaweiband2oplus.bridge.oppo.protocol.LiveCommandQueue;
import io.github.huaweiband2oplus.bridge.oppo.protocol.WorkoutLocationFrames;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import nodomain.freeyourgadget.gadgetbridge.proto.xiaomi.XiaomiProto;

/**
 * Streams phone GPS to a band workout, one {@code WorkoutLocation} frame per second.
 *
 * <p>All state changes come from the service coordinator. Location callbacks arrive on the main
 * looper and are posted back to that coordinator. The queue already owns transport ordering.
 */
public final class WorkoutLocationRelay {
    private static final long UPDATE_INTERVAL_MS = 1_000L;
    private static final long MIN_TX_INTERVAL_MS = 900L;
    private static final long FIX_TIMEOUT_MS = 30_000L;
    private static final long MAX_FIX_AGE_MS = 15_000L;
    private static final long MAX_SEED_AGE_MS = 30_000L;
    private static final long FIX_PREFERENCE_WINDOW_MS = 10_000L;
    private static final long READY_TIMEOUT_MS = 60_000L;
    private static final float MAX_ACCURACY_METERS = 50f;
    private static final float FIX_ACCURACY_SLACK_METERS = 5f;
    private static final float MAX_PLAUSIBLE_SPEED_METERS_PER_SECOND = 20f;
    private static final long MIN_JUMP_CHECK_MS = 500L;

    private enum State { IDLE, OPENED, STREAMING }

    private record Fix(int timestampSeconds, double longitude, double latitude, Double altitude,
                       Float speed, Float bearing, Float horizontalAccuracy,
                       Float verticalAccuracy, String provider) {}

    private final Context context;
    private final LiveCommandQueue queue;
    private final ScheduledExecutorService coordinator;
    private final Consumer<Boolean> foregroundListener;
    private final LocationManager locationManager;
    private final LocationListener locationListener = new LocationListener() {
        @Override public void onLocationChanged(Location location) {
            schedule(() -> acceptFix(location));
        }

        @Override public void onProviderEnabled(String provider) {
            SessionLog.line(context, "GPS_RELAY_PROVIDER enabled=" + provider);
        }

        @Override public void onProviderDisabled(String provider) {
            SessionLog.line(context, "GPS_RELAY_PROVIDER disabled=" + provider);
        }

        @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
    };

    private boolean enabled;
    private boolean foregroundRequested;
    private boolean listening;
    private boolean noFixLogged;
    private boolean fixLogged;
    private boolean seedFixLogged;
    private boolean weakFixLogged;
    private boolean lastFixSeeded;
    private boolean workoutStarted;
    private State state = State.IDLE;
    private int lastReplyQuality = -1;
    private Fix lastFix;
    private long lastFixAtMs;
    private long lastFixElapsedNanos;
    private long lastTxAtMs;
    private long lastOpenAtMs;
    private long txCount;
    private ScheduledFuture<?> emitter;

    public WorkoutLocationRelay(Context context, LiveCommandQueue queue,
            ScheduledExecutorService coordinator, Consumer<Boolean> foregroundListener) {
        this.context = context.getApplicationContext();
        this.queue = queue;
        this.coordinator = coordinator;
        this.foregroundListener = foregroundListener;
        this.locationManager = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
    }

    public synchronized void onSessionConnected(boolean enabled) {
        this.enabled = enabled;
        stopStreaming(null);
        state = State.IDLE;
        workoutStarted = false;
        lastReplyQuality = -1;
        if (enabled) SessionLog.line(context, "GPS_RELAY_ENABLED");
        requestForeground(enabled);
    }

    public synchronized void onSessionClosed() {
        stopStreaming("disconnected");
        state = State.IDLE;
        workoutStarted = false;
        lastReplyQuality = -1;
        requestForeground(false);
    }

    public synchronized void setEnabled(boolean enabled) {
        if (this.enabled == enabled) return;
        this.enabled = enabled;
        SessionLog.line(context, enabled ? "GPS_RELAY_ENABLED" : "GPS_RELAY_DISABLED");
        if (!enabled) {
            stopStreaming("disabled");
            state = State.IDLE;
            workoutStarted = false;
            lastReplyQuality = -1;
        }
        requestForeground(enabled);
    }

    /** 8/30. Replies with the phone's GPS capability before any location frame is sent. */
    public synchronized void onWorkoutOpen(int sport) {
        if (!enabled) {
            SessionLog.line(context, "GPS_RELAY_OPEN sport=" + sport + " ignored=disabled");
            return;
        }
        int code = permissionCode();
        SessionLog.line(context, "GPS_RELAY_OPEN sport=" + sport + " permission=" + code);
        if (code != WorkoutLocationFrames.REPLY_READY) {
            sendReply(code, WorkoutLocationFrames.QUALITY_READY);
            return;
        }
        boolean alreadyActive = state == State.OPENED || state == State.STREAMING;
        if (!alreadyActive) state = State.OPENED;
        lastOpenAtMs = SystemClock.elapsedRealtime();
        requestForeground(true, true);
        startUpdates();
        startEmitter();
        sendReply(replyStateCode(), qualityCode());
        if (!alreadyActive) {
            SessionLog.line(context, "GPS_RELAY_START reason=open sport=" + sport);
        }
    }

    /** 8/26. Status 0 starts, 1 pauses, 2 resumes, 3 finishes. Pausing keeps tracking. */
    public synchronized void onWorkoutStatus(XiaomiProto.WorkoutStatusWatch status) {
        if (!enabled || status == null || !status.hasStatus()) return;
        int value = status.getStatus();
        if (value == 0 || value == 1 || value == 2) {
            workoutStarted = true;
            int code = permissionCode();
            if (code != WorkoutLocationFrames.REPLY_READY) {
                sendReply(code, WorkoutLocationFrames.QUALITY_READY);
                return;
            }
            state = State.STREAMING;
            requestForeground(true, true);
            startUpdates();
            startEmitter();
            sendReply(replyStateCode(), qualityCode());
            if (value == 0) {
                SessionLog.line(context, "GPS_RELAY_START status=0 paused=false tracking=true");
            } else {
                SessionLog.line(context, "GPS_RELAY_STATUS status=" + value
                        + " paused=" + (value == 1) + " tracking=true");
            }
        } else if (value == 3) {
            workoutStarted = false;
            if (state != State.IDLE) {
                stopStreaming("finished");
                state = State.IDLE;
            }
        }
    }

    private int permissionCode() {
        boolean fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        if (!fine) {
            boolean coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
            return coarse ? WorkoutLocationFrames.REPLY_FOREGROUND_ONLY
                    : WorkoutLocationFrames.REPLY_NO_PERMISSION;
        }
        if (locationManager == null || enabledProviders().isEmpty()) {
            SessionLog.line(context, "GPS_RELAY_PROVIDER unavailable");
            return WorkoutLocationFrames.REPLY_NO_PERMISSION;
        }
        return WorkoutLocationFrames.REPLY_READY;
    }

    private void sendReply(int code, int quality) {
        lastReplyQuality = quality;
        SessionLog.line(context, "GPS_RELAY_REPLY state=" + code + " quality=" + quality);
        queue.send(WorkoutLocationFrames.openReply(code, quality)).whenComplete((ignored, error) -> {
            if (error != null) SessionLog.line(context, "GPS_RELAY_REPLY_FAIL " + code(error));
        });
    }

    private void startUpdates() {
        if (listening || locationManager == null) return;
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            SessionLog.line(context, "GPS_RELAY_TRACKING_SKIP permission");
            return;
        }
        List<String> providers = enabledProviders();
        if (providers.isEmpty()) {
            SessionLog.line(context, "GPS_RELAY_TRACKING_SKIP provider");
            return;
        }
        int requested = 0;
        for (String provider : providers) {
            try {
                locationManager.requestLocationUpdates(provider, UPDATE_INTERVAL_MS, 0f,
                        locationListener, Looper.getMainLooper());
                requested++;
                SessionLog.line(context, "GPS_RELAY_TRACKING provider=" + provider);
            } catch (SecurityException | IllegalArgumentException failure) {
                SessionLog.line(context, "GPS_RELAY_TRACKING_FAIL provider=" + provider
                        + " " + code(failure));
            }
        }
        if (requested == 0) return;
        listening = true;
        seedLastKnownLocation(providers);
    }

    private void startEmitter() {
        if (emitter != null) return;
        try {
            emitter = coordinator.scheduleAtFixedRate(this::emit, 0L, 1L, TimeUnit.SECONDS);
        } catch (RejectedExecutionException stopping) {
            SessionLog.line(context, "GPS_RELAY_EMITTER_STOPPED");
        }
    }

    private synchronized void acceptFix(Location location) {
        acceptFix(location, MAX_FIX_AGE_MS, false);
    }

    private synchronized void acceptFix(Location location, long maxAgeMs, boolean seed) {
        if (!enabled || (state != State.OPENED && state != State.STREAMING)
                || location == null) return;
        if (!location.hasAccuracy()) {
            logWeakFix(-1f);
            return;
        }
        if (location.getAccuracy() > MAX_ACCURACY_METERS) {
            logWeakFix(location.getAccuracy());
            return;
        }
        long elapsedNanos = location.getElapsedRealtimeNanos();
        if (elapsedNanos > 0) {
            if (lastFixElapsedNanos > 0 && elapsedNanos <= lastFixElapsedNanos) {
                SessionLog.line(context, "GPS_RELAY_FIX_STALE");
                return;
            }
            long elapsedAgeMs = (SystemClock.elapsedRealtimeNanos() - elapsedNanos) / 1_000_000L;
            if (elapsedAgeMs > maxAgeMs || elapsedAgeMs < -maxAgeMs) return;
        } else if (location.getTime() <= 0) {
            return;
        }
        long age = System.currentTimeMillis() - location.getTime();
        if (location.getTime() > 0 && (age > maxAgeMs || age < -MAX_FIX_AGE_MS)) return;
        if (!seed && !lastFixSeeded && lastFix != null && lastFixAtMs > 0) {
            long sinceMs = SystemClock.elapsedRealtime() - lastFixAtMs;
            if (sinceMs >= MIN_JUMP_CHECK_MS) {
                double meters = distanceMeters(lastFix.latitude(), lastFix.longitude(),
                        location.getLatitude(), location.getLongitude());
                if (meters / (sinceMs / 1000.0) > MAX_PLAUSIBLE_SPEED_METERS_PER_SECOND) {
                    SessionLog.line(context, "GPS_RELAY_FIX_JUMP distance="
                            + Math.round(meters) + " dt=" + sinceMs);
                    return;
                }
            }
        }
        if (!seed && !isBetterFix(location)) return;
        double latitude = location.getLatitude();
        double longitude = location.getLongitude();
        if (Double.isNaN(latitude) || Double.isNaN(longitude)) return;
        lastFix = new Fix(
                location.getTime() > 0 ? (int) (location.getTime() / 1000L)
                        : (int) (System.currentTimeMillis() / 1000L),
                longitude,
                latitude,
                location.hasAltitude() ? location.getAltitude() : null,
                location.hasSpeed() ? location.getSpeed() : null,
                location.hasBearing() ? location.getBearing() : null,
                location.getAccuracy(),
                location.hasVerticalAccuracy() ? location.getVerticalAccuracyMeters() : null,
                location.getProvider());
        lastFixAtMs = SystemClock.elapsedRealtime();
        lastFixElapsedNanos = elapsedNanos;
        lastFixSeeded = seed;
        noFixLogged = false;
        if (seed) {
            if (!seedFixLogged) {
                seedFixLogged = true;
                SessionLog.line(context, "GPS_RELAY_FIX provider=" + location.getProvider()
                        + " accuracy=" + Math.round(location.getAccuracy()) + " seed=true");
            }
        } else if (!fixLogged) {
            fixLogged = true;
            SessionLog.line(context, "GPS_RELAY_FIX provider=" + location.getProvider()
                    + " accuracy=" + Math.round(location.getAccuracy()));
        }
        if (lastReplyQuality == WorkoutLocationFrames.QUALITY_SEARCHING) {
            sendReply(replyStateCode(), WorkoutLocationFrames.QUALITY_READY);
        }
    }

    private synchronized void emit() {
        if (!enabled || (state != State.OPENED && state != State.STREAMING)) return;
        long now = SystemClock.elapsedRealtime();
        if (state == State.OPENED && now - lastOpenAtMs > READY_TIMEOUT_MS) {
            stopStreaming("ready-timeout");
            state = State.IDLE;
            return;
        }
        if (lastFix == null || now - lastFixAtMs > FIX_TIMEOUT_MS) {
            if (!noFixLogged) {
                SessionLog.line(context, "GPS_RELAY_NO_FIX");
                noFixLogged = true;
            }
            return;
        }
        if (now - lastTxAtMs < MIN_TX_INTERVAL_MS) return;
        lastTxAtMs = now;
        Fix fix = lastFix;
        int number = (int) ++txCount;
        queue.send(WorkoutLocationFrames.location(fix.timestampSeconds(), fix.longitude(),
                fix.latitude(), fix.altitude(), fix.speed(), fix.bearing(),
                fix.horizontalAccuracy(), fix.verticalAccuracy()))
                .whenComplete((ignored, error) -> {
                    if (error != null) SessionLog.line(context, "GPS_RELAY_TX_FAIL " + code(error));
                });
        if (number <= 3 || number % 30 == 0) {
            SessionLog.line(context, "GPS_RELAY_TX n=" + number
                    + " provider=" + fix.provider()
                    + " accuracy=" + Math.round(fix.horizontalAccuracy()));
        }
    }

    private void stopStreaming(String reason) {
        if (emitter != null) {
            emitter.cancel(false);
            emitter = null;
        }
        if (listening && locationManager != null) {
            try {
                locationManager.removeUpdates(locationListener);
            } catch (RuntimeException ignored) { }
            listening = false;
        }
        if (reason != null && state != State.IDLE) {
            SessionLog.line(context, "GPS_RELAY_STOP reason=" + reason);
        }
        lastFix = null;
        lastFixAtMs = 0;
        lastFixElapsedNanos = 0;
        lastOpenAtMs = 0;
        lastFixSeeded = false;
        noFixLogged = false;
        fixLogged = false;
        seedFixLogged = false;
        weakFixLogged = false;
        lastReplyQuality = -1;
    }

    private int replyStateCode() {
        return workoutStarted ? WorkoutLocationFrames.REPLY_ACTIVE
                : WorkoutLocationFrames.REPLY_READY;
    }

    private int qualityCode() {
        return lastFix != null
                && SystemClock.elapsedRealtime() - lastFixAtMs <= MAX_FIX_AGE_MS
                ? WorkoutLocationFrames.QUALITY_READY
                : WorkoutLocationFrames.QUALITY_SEARCHING;
    }

    private List<String> enabledProviders() {
        ArrayList<String> providers = new ArrayList<>(3);
        addProvider(providers, LocationManager.FUSED_PROVIDER);
        addProvider(providers, LocationManager.GPS_PROVIDER);
        addProvider(providers, LocationManager.NETWORK_PROVIDER);
        return providers;
    }

    private void addProvider(List<String> providers, String provider) {
        if (provider == null || providers.contains(provider)) return;
        try {
            if (locationManager.isProviderEnabled(provider)) providers.add(provider);
        } catch (RuntimeException ignored) { }
    }

    private void seedLastKnownLocation(List<String> providers) {
        for (String provider : providers) {
            try {
                Location location = locationManager.getLastKnownLocation(provider);
                if (location != null) acceptFix(location, MAX_SEED_AGE_MS, true);
            } catch (SecurityException | IllegalArgumentException ignored) { }
        }
    }

    private static double distanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double first = Math.toRadians(lat1);
        double second = Math.toRadians(lat2);
        double dLat = second - first;
        double dLon = Math.toRadians(lon2 - lon1);
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(first) * Math.cos(second) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * 6_371_000 * Math.asin(Math.sqrt(h));
    }

    private boolean isBetterFix(Location candidate) {
        if (lastFix == null || lastFixSeeded) return true;
        if (SystemClock.elapsedRealtime() - lastFixAtMs > FIX_PREFERENCE_WINDOW_MS) return true;
        Float accuracy = lastFix.horizontalAccuracy();
        return accuracy == null
                || candidate.getAccuracy() <= accuracy + FIX_ACCURACY_SLACK_METERS;
    }

    private void logWeakFix(float accuracy) {
        if (weakFixLogged) return;
        weakFixLogged = true;
        SessionLog.line(context, "GPS_RELAY_FIX_WEAK accuracy="
                + (accuracy < 0 ? "none" : Math.round(accuracy)));
    }

    private void requestForeground(boolean active) {
        requestForeground(active, false);
    }

    private void requestForeground(boolean active, boolean retry) {
        if (!retry && foregroundRequested == active) return;
        foregroundRequested = active;
        if (foregroundListener != null) foregroundListener.accept(active);
    }

    private void schedule(Runnable action) {
        try {
            coordinator.execute(action);
        } catch (RejectedExecutionException stopping) { }
    }

    private static String code(Throwable error) {
        String value = error == null ? null : error.getMessage();
        return value != null && value.matches("[A-Z][A-Z0-9_]{1,80}")
                ? value : error == null ? "" : error.getClass().getSimpleName();
    }
}
