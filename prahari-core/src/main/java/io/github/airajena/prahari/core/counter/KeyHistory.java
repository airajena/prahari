package io.github.airajena.prahari.core.counter;

import java.util.List;
import java.util.Objects;

/**
 * What one counter of one key did not count, because the shards did not keep it yet (03 §14.4).
 *
 * @param newestMicros the newest event of the key. No cell is of a later bucket
 */
public record KeyHistory(CounterSpec counter, long keyHash, long newestMicros, List<Cell> cells) {

    /** More cells than this come as several histories, so that none holds up a shard for long. */
    public static final int MAX_CELLS = 500;

    /**
     * A part of a counter.
     *
     * @param bucket the absolute number of the bucket, from {@link Window#bucketOf}
     * @param value what to add to a count or sum. For a distinct counter a payer who was last seen in this bucket,
     *     or {@link CounterTable#MANY_PAYERS} if payers were left out then because of the cap
     */
    public record Cell(long bucket, long value) {}

    public KeyHistory {
        Objects.requireNonNull(counter, "counter");
        cells = List.copyOf(cells);
        if (cells.size() > MAX_CELLS) {
            throw new IllegalArgumentException(cells.size() + " cells, but at most " + MAX_CELLS + " are allowed");
        }
    }
}
