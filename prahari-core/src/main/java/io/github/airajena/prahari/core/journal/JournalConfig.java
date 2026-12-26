package io.github.airajena.prahari.core.journal;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/**
 * Journal settings.
 *
 * @param dir where segment files live; keep it out of folders that a cloud client syncs
 * @param commitInterval longest a finished record waits before it is synced to disk (NFR-5)
 * @param commitRecords sync earlier once this many records are waiting
 * @param retention delete a segment this long after its hour ended
 */
public record JournalConfig(Path dir, Duration commitInterval, int commitRecords, Duration retention) {

    public JournalConfig {
        Objects.requireNonNull(dir, "dir");
        if (commitInterval.isNegative()) {
            throw new IllegalArgumentException("commitInterval must not be negative");
        }
        if (commitRecords < 1) {
            throw new IllegalArgumentException("commitRecords must be positive");
        }
        if (retention.compareTo(JournalRetention.NEVER_DELETE) < 0) {
            throw new IllegalArgumentException("retention must be at least " + JournalRetention.NEVER_DELETE
                    + ", because recovery reads the last 24 hours");
        }
    }

    /** Sync every 5 ms or 256 records, whichever comes first; keep 7 days. */
    public static JournalConfig in(Path dir) {
        return new JournalConfig(dir, Duration.ofMillis(5), 256, Duration.ofDays(7));
    }
}
