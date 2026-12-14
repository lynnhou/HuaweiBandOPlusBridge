// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.bandbridge.core.proto.packets;

import io.github.bandbridge.core.proto.HuaweiPacket;
import io.github.bandbridge.core.proto.HuaweiTLV;
import io.github.bandbridge.core.testing.T;

import java.util.List;

/**
 * Self-test for the workout service (0x17): WorkoutCount (17/07) and WorkoutTotals (17/08)
 * TLV layouts — the tag map comes from GB's Workout.java, so a tag slip here would
 * silently mislabel every workout in OPPO Health (hiking must land on type 506).
 */
public final class WorkoutSelfTest {

    private WorkoutSelfTest() {}

    public static void run() throws Exception {
        groupCountResponse();
        groupTotalsResponse();
        groupErrorResponses();
        groupRequestRoundTrip();
    }

    private static void groupCountResponse() throws Exception {
        T.group("Workout 17/07 count response");
        HuaweiTLV sub1 = new HuaweiTLV().put(0x06, (short) 1).put(0x07, (short) 3);
        HuaweiTLV sub2 = new HuaweiTLV().put(0x06, (short) 2).put(0x07, (short) 2);
        HuaweiTLV wire = new HuaweiTLV()
                .put(0x81, new HuaweiTLV()
                        .put(0x02, (short) 2)
                        .put(0x85, sub1)
                        .put(0x85, sub2));

        Workout.WorkoutCount.Response r = new Workout.WorkoutCount.Response(new HuaweiPacket.ParamsProvider());
        r.setTlv(new HuaweiTLV().parse(wire.serialize()));
        r.parseTlv();

        T.eq("count", (short) 2, r.count);
        T.eq("two numbers", 2, r.numbers.size());
        T.eq("first number", (short) 1, r.numbers.get(0).number);
        T.eq("first dataCount", (short) 3, r.numbers.get(0).dataCount);
        T.eq("second number", (short) 2, r.numbers.get(1).number);
        T.eq("no error", null, r.error);
    }

    private static void groupTotalsResponse() throws Exception {
        T.group("Workout 17/08 totals response");
        HuaweiTLV wire = new HuaweiTLV()
                .put(0x81, new HuaweiTLV()
                        .put(0x04, 1_700_000_000)
                        .put(0x05, 1_700_010_000)
                        .put(0x06, 320)
                        .put(0x07, 8_400)
                        .put(0x08, 12_000)
                        .put(0x09, 600)
                        .put(0x12, 540)
                        .put(0x14, (byte) 8));

        Workout.WorkoutTotals.Response r = new Workout.WorkoutTotals.Response(new HuaweiPacket.ParamsProvider());
        r.setTlv(new HuaweiTLV().parse(wire.serialize()));
        r.parseTlv();

        T.eq("start", 1_700_000_000, r.startSec);
        T.eq("end", 1_700_010_000, r.endSec);
        T.eq("calories", 320, r.calories);
        T.eq("distance m", 8_400, r.distance);
        T.eq("steps", 12_000, r.steps);
        T.eq("total seconds", 600, r.totalSec);
        T.eq("active seconds", 540, r.activeSec);
        T.eq("sport type (hiking = 8)", 8, r.type);
        T.eq("no error", null, r.error);
    }

    private static void groupErrorResponses() throws Exception {
        T.group("Workout error answers");
        Workout.WorkoutCount.Response countErr = new Workout.WorkoutCount.Response(new HuaweiPacket.ParamsProvider());
        countErr.setTlv(new HuaweiTLV().parse(new HuaweiTLV().put(0x7f, 0x249F1).serialize()));
        countErr.parseTlv();
        T.eq("count error tag", Integer.valueOf(0x249F1), countErr.error);
        T.eq("count error zeroes the list", 0, countErr.numbers.size());

        Workout.WorkoutTotals.Response totalsErr = new Workout.WorkoutTotals.Response(new HuaweiPacket.ParamsProvider());
        totalsErr.setTlv(new HuaweiTLV().parse(new HuaweiTLV().put(0x7f, 0x000186A0).serialize()));
        totalsErr.parseTlv();
        T.eq("totals error tag", Integer.valueOf(0x000186A0), totalsErr.error);
    }

    private static void groupRequestRoundTrip() throws Exception {
        T.group("Workout request serialize → parse");
        HuaweiPacket.ParamsProvider pp = new HuaweiPacket.ParamsProvider();
        pp.setTransactionsCrypted(false);
        Workout.WorkoutCount.Request countReq = new Workout.WorkoutCount.Request(pp, 1_700_000_000, 1_710_000_000);
        countReq.setEncryption(false);
        byte[] countWire = concat(countReq.serialize());
        HuaweiPacket parsed = new HuaweiPacket(pp).parse(countWire);
        T.yes("count request is complete", parsed.complete);
        T.eq("count service", Workout.id, parsed.serviceId);
        T.eq("count command", Workout.WorkoutCount.id, parsed.commandId);

        Workout.WorkoutTotals.Request totalsReq = new Workout.WorkoutTotals.Request(pp, (short) 7);
        totalsReq.setEncryption(false);
        byte[] totalsWire = concat(totalsReq.serialize());
        HuaweiPacket totalsParsed = new HuaweiPacket(pp).parse(totalsWire);
        T.yes("totals request is complete", totalsParsed.complete);
        T.eq("totals command", Workout.WorkoutTotals.id, totalsParsed.commandId);
        // TLV section: magic(1) + len(2) + marker(1) + svc(1) + cmd(1), then CRC(2) at the end
        HuaweiTLV tlv = new HuaweiTLV().parse(totalsWire, 6, totalsWire.length - 8);
        T.eq("totals request carries the workout number", Short.valueOf((short) 7),
                tlv.getObject(0x81).getShort(0x02));
    }

    /** HuaweiPacket.serialize() returns BLE slices; join them for a whole-frame parse. */
    private static byte[] concat(List<byte[]> slices) {
        int total = 0;
        for (byte[] s : slices) total += s.length;
        byte[] out = new byte[total];
        int at = 0;
        for (byte[] s : slices) { System.arraycopy(s, 0, out, at, s.length); at += s.length; }
        return out;
    }
}
