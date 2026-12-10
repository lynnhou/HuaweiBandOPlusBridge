package io.github.huaweiband2oplus.bridge;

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

    private static final int MAX_LINES = 400;
    private static final Object LOCK = new Object();
    private static volatile String lastLine;
    private static volatile long lastAt;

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
            } catch (IOException | RuntimeException ignored) {
                // A log failure must never affect the bridge.
            }
        }
    }

    /** Newest-first snapshot for the timeline UI. */
    public static List<Entry> read(Context context) {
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
        Collections.reverse(entries);
        if (entries.size() > MAX_LINES) return new ArrayList<>(entries.subList(0, MAX_LINES));
        return entries;
    }

    public static void clear(Context context) {
        synchronized (LOCK) {
            lastLine = null;
            lastAt = 0;
            try { file(context).delete(); } catch (RuntimeException ignored) { }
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
