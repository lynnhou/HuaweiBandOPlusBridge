// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * Xiaomi GPS file (sport flag set, detail type 2) to the track string OPPO Health
 * draws when a band record's version is 2. Points stay WGS84; the health map
 * converts them for China because the device type is a band.
 */
public final class SportGpsParser {
    private static final int MAX_POINTS = 1500;
    private static final double SPIKE_MIN_METERS = 15.0;
    private static final double SPIKE_DUPLICATE_METERS = 0.6;
    private static final long SPIKE_REPLAY_MIN_MS = 5_000L;
    private static final long SPIKE_REPLAY_MAX_MS = 90_000L;
    private static final long PAUSE_GAP_MS = 30_000L;
    private static final double MAX_PLAUSIBLE_SPEED_MPS = 8.0;
    private static final long SMOOTH_MAX_GAP_MS = 2_500L;
    private static final double SMOOTH_SIGMA_SECONDS = 6.0;
    private static final int SMOOTH_RADIUS = (int) Math.ceil(SMOOTH_SIGMA_SECONDS * 3);
    private static final double SIMPLIFY_EPSILON_METERS = 0.05;

    private SportGpsParser() {}

    public static Track parse(byte[] bytes) {
        if (bytes == null || bytes.length < 16) throw unsupported("UNSUPPORTED_SPORT_FILE");
        int descriptor = bytes[6] & 0xff;
        if ((descriptor & 0x80) == 0 || (descriptor & 3) != 2) throw unsupported("UNSUPPORTED_SPORT_FILE");
        int activity = (descriptor & 0x7f) >>> 2;
        if (activity != 22 && activity != 23) throw unsupported("UNSUPPORTED_SPORT_FILE");
        int version = bytes[5] & 0xff;
        if (version == 2) return parseFixedStride(bytes, 1, 4, 2);
        int validityBytes = version >= 5 ? 2 : 1;
        if (version < 3 || version > 5) throw unsupported("UNSUPPORTED_SPORT_FILE");
        if (activity == 23 && version > 4) throw unsupported("UNSUPPORTED_SPORT_FILE");
        int cursor = 8 + validityBytes;
        int end = bytes.length - 4;
        if (cursor > end) throw unsupported("UNSUPPORTED_SPORT_FILE");
        boolean time = flag(bytes, 0);
        boolean longitude = flag(bytes, 1);
        boolean latitude = flag(bytes, 2);
        if (!longitude || !latitude) throw unsupported("UNSUPPORTED_SPORT_FILE");
        boolean accuracy = flag(bytes, 3);
        boolean speed = flag(bytes, 4);
        boolean source = flag(bytes, 5);
        boolean altitude = flag(bytes, 6);
        boolean hdop = flag(bytes, 7);
        boolean runway = version >= 5 && flag(bytes, 8);
        int stride = (time ? 4 : 0) + 8 + (accuracy ? 4 : 0) + (speed || source ? 2 : 0)
                + (altitude ? 4 : 0) + (hdop ? 4 : 0) + (runway ? 1 : 0);
        int count = Integer.MAX_VALUE;
        if (version >= 4) {
            if (cursor > end - 4) throw unsupported("UNSUPPORTED_SPORT_FILE");
            count = (int) Integer.toUnsignedLong(leInt(bytes, cursor));
            cursor += 4;
            if (count < 0 || count > 100_000) throw unsupported("UNSUPPORTED_SPORT_FILE");
        }
        long headerMs = Integer.toUnsignedLong(leInt(bytes, 0)) * 1000L;
        List<double[]> points = new ArrayList<>();
        long first = 0;
        long last = 0;
        for (int i = 0; i < count && cursor <= end - stride; i++) {
            long pointMs = headerMs;
            int at = cursor;
            if (time) {
                pointMs = Integer.toUnsignedLong(leInt(bytes, at)) * 1000L;
                at += 4;
            }
            float lon = leFloat(bytes, at);
            at += 4;
            float lat = leFloat(bytes, at);
            cursor += stride;
            if (!Float.isFinite(lat) || !Float.isFinite(lon) || lat < -90f || lat > 90f || lon < -180f || lon > 180f) {
                continue;
            }
            if (lat == 0 && lon == 0) continue;
            if (points.isEmpty()) first = pointMs;
            last = pointMs;
            points.add(new double[] {lat, lon, pointMs});
        }
        if (points.size() < 2) throw unsupported("UNSUPPORTED_SPORT_FILE");
        long start = headerMs > 0 ? headerMs : first;
        long stop = Math.max(start + 1000L, Math.max(last, first));
        List<double[]> cleaned = dropImpossibleJumps(dropReplayedSpikes(points));
        List<double[]> kept = markPauseGaps(downsample(smoothTrack(cleaned)), pauseGaps(cleaned));
        return new Track(start, stop, kept.size(), payload(kept));
    }

    /**
     * Band 8 Pro GPS v2. One flag byte, then points until the CRC.
     * After time, longitude and latitude the tail is a speed float in metres per
     * second and a uint16. The top three flag bits are set on a real file and are not more fields.
     */
    private static Track parseFixedStride(byte[] bytes, int validityBytes, int speedBytes, int tailBytes) {
        int end = bytes.length - 4;
        int cursor = 8 + validityBytes;
        if (cursor > end) throw unsupported("UNSUPPORTED_SPORT_FILE");
        boolean time = flag(bytes, 0);
        if (!flag(bytes, 1) || !flag(bytes, 2)) throw unsupported("UNSUPPORTED_SPORT_FILE");
        boolean speed = flag(bytes, 3);
        int stride = (time ? 4 : 0) + 8 + (speed ? speedBytes : 0) + (flag(bytes, 4) ? tailBytes : 0);
        long headerMs = Integer.toUnsignedLong(leInt(bytes, 0)) * 1000L;
        List<double[]> points = new ArrayList<>();
        long first = 0;
        long last = 0;
        while (cursor <= end - stride) {
            long pointMs = headerMs;
            int at = cursor;
            if (time) {
                pointMs = Integer.toUnsignedLong(leInt(bytes, at)) * 1000L;
                at += 4;
            }
            float lon = leFloat(bytes, at);
            at += 4;
            float lat = leFloat(bytes, at);
            at += 4;
            double metersPerSecond = 0;
            if (speed && speedBytes == 4) {
                float reading = leFloat(bytes, at);
                if (Float.isFinite(reading) && reading > 0f && reading < 80f) metersPerSecond = reading;
            }
            cursor += stride;
            if (!Float.isFinite(lat) || !Float.isFinite(lon) || lat < -90f || lat > 90f || lon < -180f || lon > 180f) {
                continue;
            }
            if (lat == 0 && lon == 0) continue;
            if (points.isEmpty()) first = pointMs;
            last = pointMs;
            points.add(new double[] {lat, lon, pointMs, metersPerSecond});
        }
        if (points.size() < 2) throw unsupported("UNSUPPORTED_SPORT_FILE");
        long start = headerMs > 0 ? headerMs : first;
        long stop = Math.max(start + 1000L, Math.max(last, first));
        List<double[]> cleaned = dropImpossibleJumps(dropReplayedSpikes(points));
        List<double[]> kept = markPauseGaps(downsample(smoothTrack(cleaned)), pauseGaps(cleaned));
        return new Track(start, stop, kept.size(), payload(kept));
    }

    /**
     * Drops a single point that exactly repeats a point 5-90 seconds earlier while both
     * neighbours are far away. The band occasionally writes a stale location frame; the
     * result is a visible out-and-back spike and an inflated path length. Frames that
     * share a timestamp are collapsed first, because the band often writes the current
     * fix and the replayed fix with the same second.
     */
    static List<double[]> dropReplayedSpikes(List<double[]> points) {
        List<double[]> unique = dropDuplicateTimestamps(points);
        if (unique.size() < 3) return unique;
        List<double[]> kept = new ArrayList<>(unique.size());
        for (int i = 0; i < unique.size(); i++) {
            if (i > 0 && i + 1 < unique.size()
                    && distanceMeters(unique.get(i - 1), unique.get(i)) > SPIKE_MIN_METERS
                    && distanceMeters(unique.get(i), unique.get(i + 1)) > SPIKE_MIN_METERS
                    && repeatsEarlierPoint(unique, i)) {
                continue;
            }
            kept.add(unique.get(i));
        }
        return kept;
    }

    /**
     * Keeps one fix per second. When the band writes two positions for the same second,
     * the one closest to the previous distinct second is the live fix; the other is a
     * replayed old position that would otherwise survive as a spike.
     */
    static List<double[]> dropDuplicateTimestamps(List<double[]> points) {
        if (points == null || points.size() < 2) return points;
        List<double[]> kept = new ArrayList<>(points.size());
        for (double[] point : points) {
            if (kept.isEmpty() || (long) point[2] != (long) kept.get(kept.size() - 1)[2]) {
                kept.add(point);
                continue;
            }
            double[] reference = kept.size() > 1 ? kept.get(kept.size() - 2) : kept.get(kept.size() - 1);
            if (distanceMeters(point, reference) < distanceMeters(kept.get(kept.size() - 1), reference)) {
                kept.set(kept.size() - 1, point);
            }
        }
        return kept;
    }

    private static boolean repeatsEarlierPoint(List<double[]> points, int index) {
        double[] point = points.get(index);
        for (int earlier = index - 1; earlier >= 0; earlier--) {
            long gap = (long) (point[2] - points.get(earlier)[2]);
            if (gap > SPIKE_REPLAY_MAX_MS) break;
            if (gap >= SPIKE_REPLAY_MIN_MS
                    && distanceMeters(point, points.get(earlier)) <= SPIKE_DUPLICATE_METERS) {
                return true;
            }
        }
        return false;
    }

    /**
     * Removes fixes that would move faster than a band workout can. A stale fix that is
     * not an exact replay still produces an isolated 20-60 metre jump; measuring each
     * point against the last kept one removes the whole excursion. The first point after
     * a workout pause starts a new segment and is always kept.
     */
    static List<double[]> dropImpossibleJumps(List<double[]> points) {
        if (points == null || points.size() < 2) return points;
        List<double[]> kept = new ArrayList<>(points.size());
        for (double[] point : points) {
            if (kept.isEmpty()) {
                kept.add(point);
                continue;
            }
            double[] previous = kept.get(kept.size() - 1);
            long gapMs = (long) (point[2] - previous[2]);
            if (gapMs <= 0) continue;
            if (gapMs > PAUSE_GAP_MS) {
                kept.add(point);
                continue;
            }
            double speed = distanceMeters(previous, point) / (gapMs / 1000.0d);
            if (speed > MAX_PLAUSIBLE_SPEED_MPS) continue;
            kept.add(point);
        }
        return kept;
    }

    /**
     * Removes the one-second GPS zigzag before the map draws the polyline. A Gaussian
     * low-pass keeps the broad route while averaging the float coordinate grid; the
     * smoothed samples stay dense so straight roads render as lines rather than stairs.
     * Each pause or irregular sampling gap starts a new segment, so smoothing never drags
     * a point across missing data. Timestamps, speed and pause state stay unchanged.
     */
    static List<double[]> smoothTrack(List<double[]> points) {
        if (points == null || points.size() < 3) return points;
        List<double[]> smoothed = new ArrayList<>(points.size());
        int start = 0;
        while (start < points.size()) {
            int end = start + 1;
            while (end < points.size()
                    && (long) (points.get(end)[2] - points.get(end - 1)[2]) <= SMOOTH_MAX_GAP_MS) {
                end++;
            }
            smoothed.addAll(simplifySegment(smoothSegment(points, start, end)));
            start = end;
        }
        return smoothed;
    }

    private static List<double[]> smoothSegment(List<double[]> points, int start, int end) {
        List<double[]> smoothed = new ArrayList<>(end - start);
        for (int i = start; i < end; i++) {
            double[] point = points.get(i);
            if (i == start || i + 1 == end) {
                smoothed.add(point);
                continue;
            }
            double latitude = 0;
            double longitude = 0;
            double weight = 0;
            for (int index = Math.max(start, i - SMOOTH_RADIUS);
                    index <= Math.min(end - 1, i + SMOOTH_RADIUS); index++) {
                double seconds = (points.get(index)[2] - point[2]) / 1000.0d;
                if (Math.abs(seconds) > SMOOTH_RADIUS) continue;
                double current = Math.exp(-0.5d * seconds * seconds
                        / (SMOOTH_SIGMA_SECONDS * SMOOTH_SIGMA_SECONDS));
                latitude += points.get(index)[0] * current;
                longitude += points.get(index)[1] * current;
                weight += current;
            }
            double[] result = point.clone();
            result[0] = latitude / weight;
            result[1] = longitude / weight;
            smoothed.add(result);
        }
        return smoothed;
    }

    /**
     * Douglas-Peucker in local metres. Only duplicate or nearly duplicate points go; the
     * smoothed curve is kept dense so the map draws continuous bends instead of chords
     * with visible corners.
     */
    private static List<double[]> simplifySegment(List<double[]> points) {
        if (points.size() < 3) return points;
        boolean[] keep = new boolean[points.size()];
        keep[0] = true;
        keep[points.size() - 1] = true;
        Deque<int[]> stack = new ArrayDeque<>();
        stack.push(new int[] {0, points.size() - 1});
        double scale = Math.cos(Math.toRadians(points.get(0)[0]));
        while (!stack.isEmpty()) {
            int[] range = stack.pop();
            int first = range[0];
            int last = range[1];
            double ax = xMeters(points.get(first), points.get(0), scale);
            double ay = yMeters(points.get(first), points.get(0));
            double dx = xMeters(points.get(last), points.get(0), scale) - ax;
            double dy = yMeters(points.get(last), points.get(0)) - ay;
            double line = Math.hypot(dx, dy);
            double farthest = -1;
            int farthestIndex = -1;
            for (int i = first + 1; i < last; i++) {
                double px = xMeters(points.get(i), points.get(0), scale);
                double py = yMeters(points.get(i), points.get(0));
                double distance = line < 1e-9d
                        ? Math.hypot(px - ax, py - ay)
                        : Math.abs(dx * (ay - py) - dy * (ax - px)) / line;
                if (distance > farthest) {
                    farthest = distance;
                    farthestIndex = i;
                }
            }
            if (farthest > SIMPLIFY_EPSILON_METERS && farthestIndex > first) {
                keep[farthestIndex] = true;
                stack.push(new int[] {first, farthestIndex});
                stack.push(new int[] {farthestIndex, last});
            }
        }
        List<double[]> simplified = new ArrayList<>(points.size());
        for (int i = 0; i < points.size(); i++) {
            if (keep[i]) simplified.add(points.get(i));
        }
        return simplified;
    }

    private static double xMeters(double[] point, double[] origin, double scale) {
        return (point[1] - origin[1]) * 111_320d * scale;
    }

    private static double yMeters(double[] point, double[] origin) {
        return (point[0] - origin[0]) * 110_540d;
    }

    private static double distanceMeters(double[] a, double[] b) {
        double lat1 = Math.toRadians(a[0]);
        double lat2 = Math.toRadians(b[0]);
        double dLat = lat2 - lat1;
        double dLon = Math.toRadians(b[1] - a[1]);
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * 6_371_000 * Math.asin(Math.sqrt(h));
    }

    /**
     * OPPO uses one point with pause=1 to cut the line before the next segment. A workout pause
     * leaves no points behind, only a time gap, so insert that marker at the last known position.
     * Applied after downsampling so the marker itself is never thinned out.
     */
    static List<double[]> markPauseGaps(List<double[]> points) {
        if (points == null || points.size() < 2) return points;
        List<double[]> marked = new ArrayList<>(points.size() + 4);
        double[] previous = null;
        for (double[] point : points) {
            if (previous != null && (long) (point[2] - previous[2]) > PAUSE_GAP_MS) {
                marked.add(new double[] {previous[0], previous[1], previous[2] + 1, 0, 1});
            }
            marked.add(withState(point));
            previous = point;
        }
        return marked;
    }

    /**
     * Records the long time gaps before simplification. Douglas-Peucker can leave two
     * consecutive points minutes apart on a straight road; using the simplified spacing
     * to detect pauses would cut that road into pieces.
     */
    private static List<long[]> pauseGaps(List<double[]> points) {
        List<long[]> gaps = new ArrayList<>();
        for (int i = 1; i < points.size(); i++) {
            if ((long) (points.get(i)[2] - points.get(i - 1)[2]) > PAUSE_GAP_MS) {
                gaps.add(new long[] {(long) points.get(i - 1)[2], (long) points.get(i)[2]});
            }
        }
        return gaps;
    }

    /**
     * Inserts one OPPO pause point at the last rendered position before each original
     * pause gap, so simplification cannot invent or move a pause.
     */
    static List<double[]> markPauseGaps(List<double[]> points, List<long[]> gaps) {
        if (points == null || points.size() < 2) return points;
        if (gaps == null) gaps = List.of();
        boolean[] insertAfter = new boolean[points.size()];
        for (long[] gap : gaps) {
            int index = -1;
            for (int i = 0; i < points.size() && points.get(i)[2] <= gap[0]; i++) {
                index = i;
            }
            if (index < 0) index = 0;
            if (index < points.size() - 1) insertAfter[index] = true;
        }
        List<double[]> marked = new ArrayList<>(points.size() + gaps.size());
        for (int i = 0; i < points.size(); i++) {
            double[] point = points.get(i);
            marked.add(withState(point));
            if (insertAfter[i]) {
                marked.add(new double[] {point[0], point[1], point[2] + 1, 0, 1});
            }
        }
        return marked;
    }

    private static double[] withState(double[] point) {
        return new double[] {point[0], point[1], point[2],
                point.length > 3 ? point[3] : 0,
                point.length > 4 ? point[4] : 0};
    }

    /**
     * Pace samples for the Health speed chart. The chart key is {@code pace},
     * and each value is seconds per kilometre. A leading 2 is the field count.
     */
    public static String paceSeries(String gps) {
        if (gps == null || !gps.startsWith("5,")) return null;
        String[] part = gps.split(",");
        int stride;
        try {
            stride = Integer.parseInt(part[0]);
        } catch (NumberFormatException invalid) {
            return null;
        }
        if (stride < 5 || (part.length - 1) % stride != 0) return null;
        double scale = speedScale(part, stride);
        double[] speeds = new double[(part.length - 1) / stride];
        int count = 0;
        for (int i = 1 + stride; i + 4 < part.length; i += stride) {
            double speed = speedAt(part, i + 4) * scale;
            if (speed > 0) speeds[count++] = speed;
        }
        if (count < 2) return null;
        double[] ordered = Arrays.copyOf(speeds, count);
        Arrays.sort(ordered);
        // One GPS spike of 40 m/s becomes 144 km/h and stretches the chart until the ride disappears.
        double cap = Math.max(ordered[count / 2] * 4d, 6d);
        StringBuilder body = new StringBuilder("2,0,0");
        int points = 0;
        for (int i = 1 + stride; i + 4 < part.length; i += stride) {
            double speed = speedAt(part, i + 4) * scale;
            if (speed < 0.3d || speed > cap) continue;
            int pace = (int) Math.round(1000.0d / speed);
            if (pace < 30 || pace > 7200) continue;
            body.append(',').append(part[i]).append(',').append(pace);
            points++;
        }
        return points < 2 ? null : body.toString();
    }

    private static double speedScale(String[] part, int stride) {
        double[] ratios = new double[(part.length - 1) / stride];
        int count = 0;
        for (int i = 1 + stride; i + 4 + stride <= part.length; i += stride) {
            long start;
            long end;
            double startLatitude;
            double startLongitude;
            double endLatitude;
            double endLongitude;
            double raw;
            try {
                start = Long.parseLong(part[i]);
                startLatitude = Double.parseDouble(part[i + 1]);
                startLongitude = Double.parseDouble(part[i + 2]);
                raw = Double.parseDouble(part[i + 4]);
                end = Long.parseLong(part[i + stride]);
                endLatitude = Double.parseDouble(part[i + stride + 1]);
                endLongitude = Double.parseDouble(part[i + stride + 2]);
            } catch (NumberFormatException invalid) {
                continue;
            }
            double seconds = (end - start) / 1000.0d;
            if (seconds <= 0 || seconds > 5 || raw < 0.5d) continue;
            double moved = distanceMeters(startLatitude, startLongitude, endLatitude, endLongitude);
            double measured = moved / seconds;
            if (measured < 0.2d || measured > 20d) continue;
            ratios[count++] = raw / measured;
        }
        if (count < 5) return 1;
        double[] ordered = Arrays.copyOf(ratios, count);
        Arrays.sort(ordered);
        double ratio = ordered[count / 2];
        if (ratio < 3d) return 1;
        return Math.pow(10d, -Math.round(Math.log10(ratio)));
    }

    private static double distanceMeters(double startLatitude, double startLongitude,
            double endLatitude, double endLongitude) {
        double latitude = Math.toRadians((startLatitude + endLatitude) / 2d);
        double x = (endLongitude - startLongitude) * 111_320d * Math.cos(latitude);
        double y = (endLatitude - startLatitude) * 110_540d;
        return Math.hypot(x, y);
    }

    private static double speedAt(String[] part, int index) {
        try {
            return Double.parseDouble(part[index]);
        } catch (NumberFormatException invalid) {
            return 0;
        }
    }

    /** Fastest plausible pace in a {@link #paceSeries} string, or null. */
    public static Integer fastestPace(String pace) {
        if (pace == null || !pace.startsWith("2,")) return null;
        String[] part = pace.split(",");
        int best = Integer.MAX_VALUE;
        for (int i = 4; i < part.length; i += 2) {
            try {
                int value = Integer.parseInt(part[i]);
                if (value >= 30 && value < best) best = value;
            } catch (NumberFormatException invalid) {
                return null;
            }
        }
        return best == Integer.MAX_VALUE ? null : best;
    }

    /** OPPO band track: a leading 5 says each point is time, latitude, longitude, pause, speed. */
    public static String payload(List<double[]> points) {
        StringBuilder body = new StringBuilder("5,0,0,0,0,0");
        for (double[] point : points) {
            body.append(',')
                    .append((long) point[2]).append(',')
                    .append(String.format(Locale.US, "%.8f", point[0])).append(',')
                    .append(String.format(Locale.US, "%.8f", point[1]))
                    .append(',').append(point.length > 4 ? (long) point[4] : 0).append(',')
                    .append(String.format(Locale.US, "%.2f", point.length > 3 ? point[3] : 0));
        }
        return body.toString();
    }

    private static List<double[]> downsample(List<double[]> points) {
        if (points.size() <= MAX_POINTS) return points;
        List<double[]> kept = new ArrayList<>(MAX_POINTS);
        double step = (points.size() - 1) / (double) (MAX_POINTS - 1);
        for (int i = 0; i < MAX_POINTS; i++) kept.add(points.get((int) Math.round(i * step)));
        return kept;
    }

    private static boolean flag(byte[] bytes, int index) {
        return (bytes[8 + index / 8] & (1 << (7 - (index % 8)))) != 0;
    }

    private static int leInt(byte[] bytes, int offset) {
        return (bytes[offset] & 0xff) | ((bytes[offset + 1] & 0xff) << 8)
                | ((bytes[offset + 2] & 0xff) << 16) | ((bytes[offset + 3] & 0xff) << 24);
    }

    private static float leFloat(byte[] bytes, int offset) {
        return ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).getFloat();
    }

    private static IllegalArgumentException unsupported(String status) {
        return new IllegalArgumentException(status);
    }

    public static final class Track {
        public final long startMs;
        public final long endMs;
        public final int points;
        public final String payload;

        Track(long startMs, long endMs, int points, String payload) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.points = points;
            this.payload = payload;
        }
    }
}
