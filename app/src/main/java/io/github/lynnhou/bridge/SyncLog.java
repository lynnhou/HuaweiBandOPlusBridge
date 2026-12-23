package io.github.lynnhou.bridge;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Small, local, capped event log that backs the "同步日志" timeline page.
 *
 * <p>Nothing leaves the device. Lines are {@code millis \t kind \t text} in a private
 * {@code noBackupFilesDir} text file, newest appended last. {@link #read(Context)} returns
 * newest-first so the timeline always starts with the most recent event. The protocol
 * stack's {@code Probe} sink, the foreground service state changes, weather refreshes and
 * alarm mirrors all feed this ring buffer; identical lines within 2 s are coalesced so a
 * 20 s heartbeat cannot flood it.</p>
 */
public final class SyncLog {
    public static final class Entry {
        public final long at;
        public final String kind;
        public final String text;

        Entry(long at, String kind, String text) {
            this.at = at; this.kind = kind; this.text = text;
        }

        /** Compact label for the narrow left column of a timeline row. */
        public String timeLabel() {
            SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
            String clock = time.format(new Date(at));
            SimpleDateFormat day = new SimpleDateFormat("MM-dd", Locale.getDefault());
            String today = day.format(new Date());
            String thatDay = day.format(new Date(at));
            return today.equals(thatDay) ? clock : thatDay + "\n" + clock;
        }
    }

    private static final int MAX_LINES = 2000;
    private static final Object LOCK = new Object();
    private static volatile String lastLine;
    private static volatile long lastAt;
    private static int appendsSincePrune;

    private SyncLog() {}

    private static File file(Context context) {
        return new File(context.getApplicationContext().getNoBackupFilesDir(), "o2o-sync-log.txt");
    }

    /** Append one event. Safe from any thread; never throws to the caller. */
    public static void append(Context context, String kind, String text) {
        if (context == null || text == null || text.isBlank()) return;
        String safeKind = kind == null ? "log" : kind.replace('\t', ' ').replace('\n', ' ').trim();
        String safeText = text.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim();
        if (safeText.length() > 220) safeText = safeText.substring(0, 220) + "…";
        long now = System.currentTimeMillis();
        String signature = safeKind + "|" + safeText;
        synchronized (LOCK) {
            if (signature.equals(lastLine) && now - lastAt < 2_000L) return;
            lastLine = signature;
            lastAt = now;
            try {
                File f = file(context);
                String row = now + "\t" + safeKind + "\t" + safeText + "\n";
                try (FileOutputStream out = new FileOutputStream(f, true)) {
                    out.write(row.getBytes(StandardCharsets.UTF_8));
                }
                trim(f);
                // Apply the user's retention window periodically (not on every line):
                // once every 40 appends, or immediately if the file got large.
                if (++appendsSincePrune >= 40 || f.length() > 96 * 1024L) {
                    appendsSincePrune = 0;
                    prune(context, BridgePrefs.logRetentionMs(context));
                }
            } catch (IOException | RuntimeException ignored) {
                // A log failure must never affect the bridge.
            }
        }
    }

    /** Newest-first snapshot for the timeline UI; older than the retention window is hidden. */
    public static List<Entry> read(Context context) {
        List<Entry> entries = new ArrayList<>();
        long cutoff = cutoff(BridgePrefs.logRetentionMs(context));
        synchronized (LOCK) {
            File f = file(context);
            if (!f.isFile()) return Collections.emptyList();
            try (BufferedReader reader = new BufferedReader(new FileReader(f))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String[] parts = line.split("\t", 3);
                    if (parts.length < 3) continue;
                    long at;
                    try { at = Long.parseLong(parts[0]); }
                    catch (NumberFormatException ignored) { continue; }
                    if (at < cutoff) continue;
                    entries.add(new Entry(at, parts[1], parts[2]));
                }
            } catch (IOException | RuntimeException ignored) { }
        }
        Collections.reverse(entries);
        if (entries.size() > MAX_LINES) return new ArrayList<>(entries.subList(0, MAX_LINES));
        return entries;
    }

    /** Full log, oldest first, ignoring the retention window (for export/diagnostics). */
    public static List<Entry> readAll(Context context) {
        List<Entry> entries = new ArrayList<>();
        synchronized (LOCK) {
            File f = file(context);
            if (!f.isFile()) return Collections.emptyList();
            try (BufferedReader reader = new BufferedReader(new FileReader(f))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String[] parts = line.split("\t", 3);
                    if (parts.length < 3) continue;
                    long at;
                    try { at = Long.parseLong(parts[0]); }
                    catch (NumberFormatException ignored) { continue; }
                    entries.add(new Entry(at, parts[1], parts[2]));
                }
            } catch (IOException | RuntimeException ignored) { }
        }
        return entries;
    }

    /**
     * Export the FULL log (retention window ignored) as a readable text file in the app's
     * external files dir, then hand it to the share sheet. Returns the file, or null.
     * Also appends the night-guard shell's own log (thaw / start / exit lines) so a
     * morning export can prove whether the root watchdog was alive all night.
     */
    public static File export(Context context) {
        List<Entry> entries = readAll(context);
        try {
            File dir = context.getExternalFilesDir(null);
            if (dir == null) dir = context.getNoBackupFilesDir();
            java.text.SimpleDateFormat fmt =
                    new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault());
            File out = new File(dir, "o2o-sync-log-" + System.currentTimeMillis() + ".txt");
            try (FileOutputStream os = new FileOutputStream(out)) {
                StringBuilder sb = new StringBuilder();
                sb.append("O2O 同步日志导出 ﾷ ").append(fmt.format(new java.util.Date()))
                        .append(" · 共 ").append(entries.size()).append(" 条\n\n");
                for (Entry e : entries) {
                    sb.append(fmt.format(new java.util.Date(e.at))).append(" [")
                            .append(e.kind).append("] ").append(e.text).append('\n');
                }
                File guard = new File(context.getApplicationContext().getNoBackupFilesDir(),
                        NightGuard.LOG_FILE);
                if (guard.isFile()) {
                    sb.append("\n── 夜间保活看门狗日志（Root shell 自己的记录）──\n");
                    try (java.io.BufferedReader reader =
                                 new java.io.BufferedReader(new java.io.FileReader(guard))) {
                        List<String> lines = new ArrayList<>();
                        String line;
                        while ((line = reader.readLine()) != null) lines.add(line);
                        int from = Math.max(0, lines.size() - 60);
                        for (int i = from; i < lines.size(); i++) sb.append(lines.get(i)).append('\n');
                    } catch (IOException | RuntimeException ignored) { }
                }
                os.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
            return out;
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    public static void clear(Context context) {
        synchronized (LOCK) {
            lastLine = null;
            lastAt = 0;
            appendsSincePrune = 0;
            try { file(context).delete(); } catch (RuntimeException ignored) { }
        }
    }

    /** Called after a confirmed OPPO Health write: keep only a short recent trace. */
    public static void trimToRecent(Context context, long windowMs) {
        prune(context, windowMs);
    }

    /** Re-apply the chosen retention right after the user changes it in Settings. */
    public static void prune(Context context) {
        prune(context, BridgePrefs.logRetentionMs(context));
    }

    private static long cutoff(long keepMs) {
        return keepMs == Long.MAX_VALUE ? Long.MIN_VALUE
                : System.currentTimeMillis() - keepMs;
    }

    /** Rewrite the file keeping only entries newer than {@code keepMs} and the last 400 lines. */
    private static void prune(Context context, long keepMs) {
        synchronized (LOCK) {
            File f = file(context);
            if (!f.isFile()) return;
            long min = cutoff(keepMs);
            List<String> kept = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(new FileReader(f))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    int tab = line.indexOf('\t');
                    if (tab <= 0) continue;
                    long at;
                    try { at = Long.parseLong(line.substring(0, tab)); }
                    catch (NumberFormatException ignored) { continue; }
                    if (at >= min) kept.add(line);
                }
            } catch (IOException | RuntimeException ignored) {
                return;
            }
            if (kept.size() > MAX_LINES) {
                kept = new ArrayList<>(kept.subList(kept.size() - MAX_LINES, kept.size()));
            }
            try (FileOutputStream out = new FileOutputStream(f, false)) {
                for (String line : kept) {
                    out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException | RuntimeException ignored) { }
        }
    }

    /** Keep only the tail of the file so it cannot grow without bound. */
    private static void trim(File f) throws IOException {
        if (f.length() < 96 * 1024L) return;
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = reader.readLine()) != null) lines.add(line);
        }
        if (lines.size() <= MAX_LINES) return;
        List<String> tail = lines.subList(lines.size() - MAX_LINES, lines.size());
        try (FileOutputStream out = new FileOutputStream(f, false)) {
            for (String line : tail) {
                out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            }
        }
    }
}
