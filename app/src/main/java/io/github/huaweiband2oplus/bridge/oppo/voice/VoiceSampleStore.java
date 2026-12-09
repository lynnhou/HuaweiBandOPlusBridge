// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.voice;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;

/** Bounded storage for raw voice samples. Every write prunes older recordings. */
public final class VoiceSampleStore {
    static final int MAX_FILES = 5;
    static final long MAX_TOTAL_BYTES = 256L * 1024;
    private static final Object LOCK = new Object();

    private VoiceSampleStore() {}

    public static File directory(Context context) {
        return new File(context.getNoBackupFilesDir(), "voice-samples");
    }

    /** Writes one sample and keeps the directory within the count and byte budget. */
    static File save(File directory, byte[] stream, int maximumSampleBytes, long timestamp)
            throws IOException {
        if (stream == null || stream.length == 0 || maximumSampleBytes <= 0) return null;
        synchronized (LOCK) {
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new IOException("VOICE_SAMPLE_DIRECTORY");
            }
            File target = uniqueTarget(directory, timestamp);
            int length = Math.min(stream.length, maximumSampleBytes);
            try (FileOutputStream out = new FileOutputStream(target)) {
                out.write(stream, 0, length);
            }
            try {
                Files.setPosixFilePermissions(target.toPath(),
                        EnumSet.of(PosixFilePermission.OWNER_READ,
                                PosixFilePermission.OWNER_WRITE));
            } catch (Exception ignored) { }
            prune(directory, MAX_FILES, MAX_TOTAL_BYTES);
            return target;
        }
    }

    static int prune(File directory) {
        return prune(directory, MAX_FILES, MAX_TOTAL_BYTES);
    }

    /** Newest samples win; both the file count and the total byte budget are hard limits. */
    static int prune(File directory, int maxFiles, long maxBytes) {
        if (directory == null || maxFiles < 1 || maxBytes <= 0) return 0;
        synchronized (LOCK) {
            File[] listed = samples(directory);
            if (listed.length == 0) return 0;
            List<File> sorted = new ArrayList<>(Arrays.asList(listed));
            sorted.sort(Comparator.comparingLong(File::lastModified).reversed()
                    .thenComparing(File::getName, Comparator.reverseOrder()));
            long total = 0;
            int kept = 0;
            int removed = 0;
            for (File file : sorted) {
                long size = file.length();
                if (size <= 0 || kept >= maxFiles || total + size > maxBytes) {
                    if (file.delete()) removed++;
                    continue;
                }
                kept++;
                total += size;
            }
            return removed;
        }
    }

    /** Removes every saved sample and the directory when it becomes empty. */
    public static int clear(File directory) {
        if (directory == null) return 0;
        synchronized (LOCK) {
            int removed = 0;
            File[] listed = samples(directory);
            for (File file : listed) {
                if (file.delete()) removed++;
            }
            if (directory.isDirectory()) {
                File[] remaining = directory.listFiles();
                if (remaining != null && remaining.length == 0) directory.delete();
            }
            return removed;
        }
    }

    private static File uniqueTarget(File directory, long timestamp) {
        File target = new File(directory,
                String.format(Locale.ROOT, "voice-%d.raw", timestamp));
        for (int suffix = 1; target.exists() && suffix < 1_000; suffix++) {
            target = new File(directory,
                    String.format(Locale.ROOT, "voice-%d-%d.raw", timestamp, suffix));
        }
        return target;
    }

    private static File[] samples(File directory) {
        File[] files = directory.listFiles((parent, name) ->
                name.startsWith("voice-") && name.endsWith(".raw"));
        return files == null ? new File[0] : files;
    }
}
