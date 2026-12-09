// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.protocol;

import nodomain.freeyourgadget.gadgetbridge.proto.xiaomi.XiaomiProto;

/**
 * Frames used by the vendor app while a workout needs phone GPS.
 *
 * <p>The band sends {@code WorkoutOpenWatch} on 8/30 when it wants a location source, accepts a
 * {@code WorkoutOpenReply} on the same command pair, and streams {@code WorkoutLocation} back on
 * 8/48. The golden frame in {@code WorkoutLocationFramesTest} is copied from a captured walk.
 */
public final class WorkoutLocationFrames {
    public static final int TYPE_WORKOUT = 8;
    public static final int SUBTYPE_WORKOUT_STATUS = 26;
    public static final int SUBTYPE_WORKOUT_OPEN = 30;
    public static final int SUBTYPE_WORKOUT_LOCATION = 48;

    public static final int REPLY_READY = 0;
    public static final int REPLY_ACTIVE = 1;
    public static final int REPLY_NO_PERMISSION = 3;
    public static final int REPLY_FOREGROUND_ONLY = 5;
    public static final int QUALITY_SEARCHING = 2;
    public static final int QUALITY_READY = 10;

    private WorkoutLocationFrames() {}

    /** 8/30 answer. The vendor app uses 2 and 10 in the two trailing fields. */
    public static XiaomiProto.Command openReply(int code) {
        return openReply(code, QUALITY_READY);
    }

    /**
     * 8/30 answer with an explicit fix quality. Captured vendor replies use quality 2 while the
     * phone is still searching and quality 10 once a location is available.
     */
    public static XiaomiProto.Command openReply(int code, int quality) {
        XiaomiProto.WorkoutOpenReply reply = XiaomiProto.WorkoutOpenReply.newBuilder()
                .setUnknown1(code)
                .setUnknown2(2)
                .setUnknown3(quality)
                .build();
        return XiaomiProto.Command.newBuilder()
                .setType(TYPE_WORKOUT)
                .setSubtype(SUBTYPE_WORKOUT_OPEN)
                .setHealth(XiaomiProto.Health.newBuilder().setWorkoutOpenReply(reply))
                .build();
    }

    /**
     * 8/48 location frame. Optional values stay absent when the fix has no such field, matching
     * the captured frames where speed and bearing are omitted early in a walk.
     */
    public static XiaomiProto.Command location(int timestampSeconds, double longitude,
            double latitude, Double altitudeMeters, Float speedMetersPerSecond,
            Float bearingDegrees, Float horizontalAccuracyMeters, Float verticalAccuracyMeters) {
        XiaomiProto.WorkoutLocation.Builder location = XiaomiProto.WorkoutLocation.newBuilder()
                .setUnknown1(1)
                .setTimestamp(timestampSeconds)
                .setLongitude(longitude)
                .setLatitude(latitude);
        if (altitudeMeters != null) location.setAltitude(altitudeMeters);
        if (speedMetersPerSecond != null) location.setSpeed(speedMetersPerSecond);
        if (bearingDegrees != null) location.setBearing(bearingDegrees);
        if (horizontalAccuracyMeters != null) {
            location.setHorizontalAccuracy(horizontalAccuracyMeters);
        }
        if (verticalAccuracyMeters != null) {
            location.setVerticalAccuracy(verticalAccuracyMeters);
        }
        return XiaomiProto.Command.newBuilder()
                .setType(TYPE_WORKOUT)
                .setSubtype(SUBTYPE_WORKOUT_LOCATION)
                .setHealth(XiaomiProto.Health.newBuilder().setWorkoutLocation(location))
                .build();
    }
}
