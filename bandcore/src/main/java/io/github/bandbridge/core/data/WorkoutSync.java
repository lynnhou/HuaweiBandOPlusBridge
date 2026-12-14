// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.bandbridge.core.data;

import io.github.bandbridge.core.Probe;
import io.github.bandbridge.core.proto.HuaweiPacket;
import io.github.bandbridge.core.proto.packets.Workout;
import io.github.bandbridge.core.transport.RequestRunner;

import java.util.ArrayList;
import java.util.List;

/**
 * 手环自己记录的运动（service 17）：17/07 列出时间窗内的运动，17/08 拉每条的摘要
 * （真实开始/结束/卡路里/距离/步数/总时长/活跃时长/运动类型 byte）。
 *
 * <p>只拉摘要：17/0A 数据块与 GPS 文件大得多，OPPO 健康展示一条运动记录用不到，
 * 所以这里不碰它们（GB 会拉，本桥不拉）。只能在 worker 线程跑（RequestRunner.call 阻塞）。</p>
 */
public final class WorkoutSync {

    public static final class Summary {
        public final int number;
        public final int startSec, endSec, totalSec, activeSec;
        public final int calories, distance, steps, type;

        Summary(int number, int startSec, int endSec, int totalSec, int activeSec,
                int calories, int distance, int steps, int type) {
            this.number = number;
            this.startSec = startSec;
            this.endSec = endSec;
            this.totalSec = totalSec;
            this.activeSec = activeSec;
            this.calories = calories;
            this.distance = distance;
            this.steps = steps;
            this.type = type;
        }
    }

    private static final long T = 6000L;
    private static final int MAX_WORKOUTS = 50;   // 防呆：一轮最多 50 条

    private final RequestRunner rr;

    public WorkoutSync(RequestRunner rr) { this.rr = rr; }

    public List<Summary> run(int startSec, int endSec) throws InterruptedException {
        List<Summary> out = new ArrayList<>();
        HuaweiPacket.ParamsProvider pp = rr.params();
        List<Workout.WorkoutCount.Response.Numbers> list;
        try {
            HuaweiPacket p = rr.call(new Workout.WorkoutCount.Request(pp, startSec, endSec), T, "WorkoutCount");
            if (!(p instanceof Workout.WorkoutCount.Response)) {
                probe("count | type=" + p.getClass().getSimpleName());
                return out;
            }
            Workout.WorkoutCount.Response r = (Workout.WorkoutCount.Response) p;
            if (r.error != null) {
                probe("count | error " + r.error);
                return out;
            }
            list = r.numbers;
            probe("count | " + list.size() + " workouts  from=" + startSec + " to=" + endSec);
        } catch (InterruptedException ie) { throw ie; }
        catch (Throwable t) { probe("count fail | " + why(t)); return out; }

        int bad = 0;
        for (Workout.WorkoutCount.Response.Numbers n : list) {
            if (out.size() >= MAX_WORKOUTS) break;
            try {
                HuaweiPacket p = rr.call(new Workout.WorkoutTotals.Request(pp, n.number), T,
                        "WorkoutTotals#" + n.number);
                if (!(p instanceof Workout.WorkoutTotals.Response)) { bad++; continue; }
                Workout.WorkoutTotals.Response r = (Workout.WorkoutTotals.Response) p;
                if (r.error != null || r.startSec <= 0 || r.endSec <= r.startSec) { bad++; continue; }
                out.add(new Summary(n.number, r.startSec, r.endSec, r.totalSec, r.activeSec,
                        r.calories, r.distance, r.steps, r.type));
            } catch (InterruptedException ie) { throw ie; }
            catch (Throwable t) {
                bad++;
                if (bad <= 3) probe("totals #" + n.number + " fail | " + why(t));
                if (bad >= 8) { probe("too many bad totals, stop"); break; }
            }
        }
        probe("done | workouts=" + out.size() + " bad=" + bad);
        return out;
    }

    private static String why(Throwable t) {
        return t.getClass().getSimpleName() + (t.getMessage() == null ? "" : " " + t.getMessage());
    }

    private static void probe(String what) { Probe.post("hwworkout", what); }
}
