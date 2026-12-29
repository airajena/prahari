package io.github.airajena.prahari.core.journal;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * Deletes old segments (06 §3.8): those past the retention time, and, when the disk is nearly full,
 * the oldest ones early. Nothing from the last 48 hours is ever deleted, because recovery needs 24.
 */
final class JournalRetention {

    static final Duration NEVER_DELETE = Duration.ofHours(48);

    private static final long MIN_FREE_BYTES = 5L << 30;

    /** Free and total bytes of the disk. */
    record Disk(long free, long total) {
        boolean isLow() {
            return free < Math.max(total / 10, MIN_FREE_BYTES);
        }

        static Disk of(Path dir) throws IOException {
            FileStore store = Files.getFileStore(dir);
            return new Disk(store.getUsableSpace(), store.getTotalSpace());
        }
    }

    private JournalRetention() {}

    /** @param heldFromMicros segments with records from here on are being read, so they stay */
    static void sweep(Path dir, long nowMicros, Duration keep, long heldFromMicros, Disk disk, JournalListener listener)
            throws IOException {
        List<SegmentName> oldestFirst = SegmentName.list(dir);
        long free = disk.free();
        for (SegmentName segment : oldestFirst) {
            long ageMicros = nowMicros - (segment.hourStartMicros() + SegmentName.HOUR_MICROS);
            boolean expired = ageMicros > keep.toNanos() / 1_000;
            boolean mayGoEarly = ageMicros > NEVER_DELETE.toNanos() / 1_000 && new Disk(free, disk.total()).isLow();
            boolean held = segment.hourStartMicros() + SegmentName.HOUR_MICROS > heldFromMicros;
            if (held || !expired && !mayGoEarly) {
                return; // the rest are newer
            }
            Path file = segment.in(dir);
            long size = Files.size(file);
            Files.delete(file);
            free += size;
            listener.segmentDeleted(segment.toString());
        }
    }
}
