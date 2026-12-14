package io.github.lynnhou.bridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Derives workout sessions from the band's minute-level step / heart-rate archive.
 *
 * <p>Important, stated plainly: bandcore does <b>not</b> implement Huawei's native workout
 * file download (0x2C / 0x28 sport records). Rather than fake a protocol we cannot verify,
 * this detector recognises sustained activity windows in the minute archive that we already
 * pull for steps and heart rate, and turns them into OPPO {@code sport_session} records.</p>
 *
 * <p>An "indoor walk" on Band 9 therefore appears in OPPO Health as 室内健走 (mode 19); faster
 * cadence becomes 室内跑步 (mode 10). Distances / calories are estimates from step count and
 * a default stride, because the band's workout summary (which carries the real values) is not
 * downloaded. The step and heart-rate totals themselves are real band data.</p>
 *
 * <p>Pure Java + org.json so it can be exercised by the offline self-test.</p>
 */
public final class WorkoutDetector {

    /** OPPO sport modes (must be members of HealthRecord.SPORT_MODES). */
    public static final int MODE_INDOOR_WALK = 19;   // 室内健走
    public static final int MODE_INDOOR_RUN = 10;    // 室内跑步

    private static final int MIN_CADENCE = 60;        // steps/min to count as active walking
    private static final int MIN_MINUTES = 10;        // shorter windows are daily activity, not a workout
    private static final int GAP_TOLERANCE = 2;       // allow short pauses inside one session
    private static final long SETTLE_MS = 3L * 60_000L; // only publish a session once it has ended
    private static final double STRIDE_M = 0.68;       // metres per step (estimate)
    private static final double KCAL_PER_STEP = 0.04;  // estimate

    private WorkoutDetector() {}

    public static final class Session {
        public final long startMs;
        public final long endMs;
        public final int mode;
        public final int steps;
        public final int durationSec;
        public final int distanceM;
        public final int calories;
        public final int avgHeart;
        public final int avgCadence;

        Session(long startMs, long endMs, int mode, int steps, int durationSec,
                int distanceM, int calories, int avgHeart, int avgCadence) {
            this.startMs = startMs; this.endMs = endMs; this.mode = mode; this.steps = steps;
            this.durationSec = durationSec; this.distanceM = distanceM; this.calories = calories;
            this.avgHeart = avgHeart; this.avgCadence = avgCadence;
        }

        /** Stable identity so the same window is never enqueued twice. */
        public String key() { return startMs + ":" + endMs + ":" + mode; }

        public JSONObject toMeasurementJson(String deviceId, String timezone, String fingerprint) {
            JSONObject item = new JSONObject();
            try {
                item.put("recordId", deviceId + ":sport_session:" + startMs + ":continuous");
                item.put("deviceId", deviceId);
                item.put("kind", "sport_session");
                item.put("startMs", startMs);
                item.put("endMs", endMs);
                item.put("value", mode);
                item.put("stage", JSONObject.NULL);
                item.put("timezone", timezone);
                item.put("sourceFingerprint", fingerprint);
                item.put("measurementMode", "continuous");
                item.put("complete", false);
                item.put("calories", calories);
                item.put("distance", distanceM);
                item.put("reps", steps);
                if (avgHeart > 0) item.put("heart", avgHeart);
                item.put("duration", durationSec);
                if (avgCadence > 0) item.put("avgCadence", avgCadence);
            } catch (Exception impossible) {
                throw new IllegalStateException("WORKOUT_SERIALIZE_FAILED", impossible);
            }
            return item;
        }
    }

    /**
     * @param samples  output of {@code BandSession.samples().query(from,to)}: parallel arrays
     *                 {@code t} (seconds), {@code steps}, {@code hr}
     * @param nowMs    current wall clock; a session ending within {@link #SETTLE_MS} is skipped
     *                 so a workout still in progress is not repeatedly rewritten
     */
    public static List<Session> detect(JSONObject samples, long nowMs) {
        List<Session> out = new ArrayList<>();
        if (samples == null) return out;
        JSONArray t = samples.optJSONArray("t");
        JSONArray steps = samples.optJSONArray("steps");
        JSONArray hr = samples.optJSONArray("hr");
        if (t == null || steps == null || t.length() == 0) return out;

        int n = Math.min(t.length(), Math.min(steps.length(), hr == null ? Integer.MAX_VALUE : hr.length()));
        int start = -1, lastActive = -1;
        for (int i = 0; i <= n; i++) {
            boolean active = i < n && steps.optInt(i, 0) >= MIN_CADENCE;
            if (active) {
                if (start < 0) start = i;
                lastActive = i;
            }
            boolean gapTooBig = start >= 0 && i - lastActive > GAP_TOLERANCE;
            boolean ended = gapTooBig || i == n;
            if (!ended) continue;
            if (start >= 0) {
                int end = lastActive;                     // inclusive
                Session s = build(t, steps, hr, start, end, nowMs);
                if (s != null) out.add(s);
                start = -1; lastActive = -1;
            }
        }
        return out;
    }

    private static Session build(JSONArray t, JSONArray steps, JSONArray hr,
                                  int from, int to, long nowMs) {
        int minutes = to - from + 1;
        if (minutes < MIN_MINUTES) return null;
        long firstSec = t.optLong(from, 0L);
        long lastSec = t.optLong(to, 0L);
        if (firstSec <= 0 || lastSec < firstSec) return null;
        long startMs = firstSec * 1000L;
        long endMs = (lastSec + 60L) * 1000L;
        if (nowMs - endMs < SETTLE_MS) return null;      // still in progress / just finished

        int totalSteps = 0, hrSum = 0, hrCount = 0, peakCadence = 0;
        for (int i = from; i <= to; i++) {
            int s = steps.optInt(i, 0);
            totalSteps += Math.max(0, s);
            peakCadence = Math.max(peakCadence, s);
            int h = hr == null ? 0 : hr.optInt(i, 0);
            if (h >= 40 && h <= 220) { hrSum += h; hrCount++; }
        }
        if (totalSteps < MIN_CADENCE * MIN_MINUTES / 2) return null;

        int durationSec = (int) ((endMs - startMs) / 1000L);
        if (durationSec < 60 || durationSec > 48 * 3600) return null;
        int avgCadence = Math.min(300, Math.max(1, totalSteps / Math.max(1, minutes)));
        int avgHeart = hrCount == 0 ? 0 : Math.min(250, Math.max(1, hrSum / hrCount));
        int distanceM = (int) Math.min(1_000_000L, Math.round(totalSteps * STRIDE_M));
        int calories = (int) Math.min(100_000L, Math.round(totalSteps * KCAL_PER_STEP));
        // Fallback only (real band workouts now come from service 17/08 with their true type):
        // step windows cannot tell indoor from outdoor, so default to the outdoor modes —
        // most users run / walk outdoors and OPPO Health shows these as the common types.
        // 1 = 健走 (OPPO), 2 = 户外跑步 (OPPO); 19 / 10 are the indoor modes, unreachable here.
        int mode = avgCadence >= 145 ? 2 : 1;
        return new Session(startMs, endMs, mode, Math.min(totalSteps, 1_000_000),
                durationSec, distanceM, calories, avgHeart, avgCadence);
    }
}
