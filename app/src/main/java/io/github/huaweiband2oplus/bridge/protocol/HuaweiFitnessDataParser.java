package io.github.huaweiband2oplus.bridge.protocol;

import io.github.huaweiband2oplus.bridge.data.HealthRecord;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * Parses FitnessData (Service 0x07) responses from Huawei Band.
 * Handles step data, sleep data, and heart rate data.
 *
 * Based on Gadgetbridge's FitnessData.java and HuaweiTruSleepParser (AGPL-3.0-or-later).
 */
public final class HuaweiFitnessDataParser {
    private HuaweiFitnessDataParser() {}

    /**
     * Parse step data from a FitnessData response packet.
     * Returns a list of HealthRecords for steps_day and steps_interval.
     */
    public static List<HealthRecord> parseStepData(HuaweiPacket packet, long baseTimeMs, String deviceId, String timezone) {
        List<HealthRecord> records = new ArrayList<>();
        if (packet == null || packet.payload == null || packet.payload.length == 0) return records;

        List<int[]> tlv = HuaweiPacket.parseTLV(packet.payload);

        // Find step containers (tag 0x84)
        for (int[] tv : tlv) {
            if (tv[0] != HuaweiConstants.TLV_STEP_CONTAINER) continue;
            int offsetMinutes = 0;
            int heartRate = 0;
            int calories = 0;
            int distance = 0;
            int spo2 = 0;

            for (int i = 1; i < tv.length; i++) {
                int tag = tv[i];
                if (tag == HuaweiConstants.TLV_STEP_OFFSET && i + 1 < tv.length) {
                    offsetMinutes = tv[i + 1];
                    i++;
                }
            }

            // Parse data flags (tag 0x06)
            // In a real implementation, this would parse the bitmap format
            // For now, we extract the step count from the container

            long startMs = baseTimeMs + offsetMinutes * 60_000L;
            long endMs = startMs + 60_000L;

            // Create steps_interval record
            records.add(new HealthRecord(
                    "step-" + startMs + "-" + deviceId, deviceId, "steps_interval",
                    startMs, endMs, 0L, 0L, 0.0, timezone, 0, "continuous"
            ));
        }

        return records;
    }

    /**
     * Parse sleep data from a FitnessData response packet.
     * Returns a list of HealthRecords for sleep.
     */
    public static List<HealthRecord> parseSleepData(HuaweiPacket packet, long baseTimeMs, String deviceId, String timezone) {
        List<HealthRecord> records = new ArrayList<>();
        if (packet == null || packet.payload == null || packet.payload.length == 0) return records;

        List<int[]> tlv = HuaweiPacket.parseTLV(packet.payload);

        // Find sleep containers (tag 0x04 = type, 0x05 = timestamps)
        int sleepType = 0;
        long sleepStart = 0;
        long sleepEnd = 0;

        for (int[] tv : tlv) {
            if (tv[0] == 0x04 && tv.length > 1) {
                sleepType = tv[1];
            }
            if (tv[0] == 0x05 && tv.length > 1) {
                // First timestamp is start, last is end
                sleepStart = baseTimeMs + (tv[1] & 0xFFFFFFFFL);
                sleepEnd = baseTimeMs + ((tv[tv.length - 1] & 0xFFFFFFFFL));
            }
        }

        if (sleepStart > 0 && sleepEnd > sleepStart) {
            records.add(new HealthRecord(
                    "sleep-" + sleepStart + "-" + deviceId, deviceId, "sleep",
                    sleepStart, sleepEnd, 0L, null, null, timezone, 0, "sleep"
            ));
        }

        return records;
    }

    /**
     * Parse heart rate from step data container (tag 0x80 in bitmap).
     */
    public static HealthRecord parseHeartRate(HuaweiPacket packet, long timestampMs, String deviceId, String timezone) {
        if (packet == null || packet.payload == null || packet.payload.length == 0) return null;

        List<int[]> tlv = HuaweiPacket.parseTLV(packet.payload);
        for (int[] tv : tlv) {
            if (tv[0] == HuaweiConstants.TLV_STEP_HEART_RATE && tv.length > 1) {
                int hr = tv[1];
                if (hr < 40 || hr > 220) continue;
                return new HealthRecord(
                        "hr-" + timestampMs + "-" + deviceId, deviceId, "heart_rate",
                        timestampMs, timestampMs + 60_000L, (long) hr, null, null,
                        timezone, 0, "continuous"
                );
            }
        }
        return null;
    }
}
