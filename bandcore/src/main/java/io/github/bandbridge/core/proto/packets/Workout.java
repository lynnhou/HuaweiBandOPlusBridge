// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.bandbridge.core.proto.packets;

import io.github.bandbridge.core.proto.HuaweiPacket;
import io.github.bandbridge.core.proto.HuaweiTLV;

import java.util.ArrayList;
import java.util.List;

/**
 * Workout service (0x17) — the band's own recorded workouts.
 *
 * <p>GB's HuaweiWorkoutSyncManager over service 17: 17/07 WorkoutCount lists the workouts in a
 * time window; 17/08 WorkoutTotals gives one workout's real summary (start / end / calories /
 * distance / steps / total and active seconds / the band's sport type byte). We only need the
 * summaries — the data chunks (17/0A) and GPS files are far bigger and not needed to show a
 * workout row in OPPO Health.</p>
 *
 * <p>TLV layout (from GB's Workout.java, verified against joyofit's protocol notes):
 * count: 0x81{0x02: count, 0x85: [0x06: number, 0x07: dataCount, ...]};
 * totals: 0x81{0x04: start, 0x05: end, 0x06: kcal, 0x07: distance m, 0x08: steps,
 * 0x09: total seconds, 0x12: active seconds, 0x14: sport type byte}.</p>
 */
public final class Workout {

    public static final byte id = 0x17;

    public static class WorkoutCount {
        public static final byte id = 0x07;

        public static class Request extends HuaweiPacket {
            public Request(HuaweiPacket.ParamsProvider pp, int startSec, int endSec) {
                super(pp);
                this.serviceId = Workout.id;
                this.commandId = id;
                this.tlv = new HuaweiTLV()
                        .put(0x81, new HuaweiTLV()
                                .put(0x03, startSec)
                                .put(0x04, endSec));
                this.complete = true;
            }
        }

        public static class Response extends HuaweiPacket {
            public short count = 0;
            public final List<Numbers> numbers = new ArrayList<>();
            public Integer error = null;

            public Response(HuaweiPacket.ParamsProvider pp) { super(pp); }

            @Override
            public void parseTlv() throws HuaweiPacket.ParseException {
                if (tlv.contains(0x7f)) {
                    error = tlv.getInteger(0x7f);
                    return;
                }
                HuaweiTLV container = tlv.getObject(0x81);
                count = container.getShort(0x02);
                if (count == 0) return;
                for (HuaweiTLV sub : container.getObjects(0x85)) {
                    short number = sub.getShort(0x06);
                    short dataCount = sub.getShort(0x07);
                    if (number == 0 && dataCount == 0) continue;   // device sends an empty tail entry
                    Numbers item = new Numbers();
                    item.number = number;
                    item.dataCount = dataCount;
                    numbers.add(item);
                }
            }

            public static final class Numbers {
                public short number;
                public short dataCount;
            }
        }
    }

    public static class WorkoutTotals {
        public static final byte id = 0x08;

        public static class Request extends HuaweiPacket {
            public Request(HuaweiPacket.ParamsProvider pp, short number) {
                super(pp);
                this.serviceId = Workout.id;
                this.commandId = id;
                this.tlv = new HuaweiTLV()
                        .put(0x81, new HuaweiTLV().put(0x02, number));
                this.complete = true;
            }
        }

        public static class Response extends HuaweiPacket {
            public Integer error = null;
            public int startSec, endSec, totalSec, activeSec;
            public int calories = -1, distance = -1, steps = -1;
            /** Band's sport type byte; -1 when the firmware did not send one. */
            public int type = -1;

            public Response(HuaweiPacket.ParamsProvider pp) { super(pp); }

            @Override
            public void parseTlv() throws HuaweiPacket.ParseException {
                if (tlv.contains(0x7f)) {
                    error = tlv.getInteger(0x7f);
                    return;
                }
                HuaweiTLV container = tlv.getObject(0x81);
                startSec = container.getInteger(0x04);
                endSec = container.getInteger(0x05);
                calories = container.getInteger(0x06, -1);
                distance = container.getInteger(0x07, -1);
                steps = container.getInteger(0x08, -1);
                totalSec = container.getInteger(0x09, -1);
                activeSec = container.getInteger(0x12, -1);
                Byte t = container.getByte(0x14, null);
                if (t != null) type = t & 0xFF;
            }
        }
    }
}
