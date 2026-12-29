package io.github.airajena.prahari.core.stats;

import java.util.Arrays;
import java.util.concurrent.atomic.LongAdder;

/**
 * Counts values in fixed buckets, for metrics. Any number of threads may record and read. Recording
 * allocates nothing, so a shard thread may do it for every message (NFR-7).
 *
 * <p>A reader may see a value in {@link #counts} that is not yet in {@link #sum}, or the other way round.
 * That does no harm to a metric.
 */
public final class Histogram {

    private final long[] upperBounds;
    private final LongAdder[] counts;
    private final LongAdder sum = new LongAdder();

    /** @param upperBounds the largest value of every bucket, rising. Larger values go into one more bucket */
    public Histogram(long... upperBounds) {
        for (int i = 1; i < upperBounds.length; i++) {
            if (upperBounds[i] <= upperBounds[i - 1]) {
                throw new IllegalArgumentException("bounds must rise: " + Arrays.toString(upperBounds));
            }
        }
        this.upperBounds = upperBounds.clone();
        this.counts = new LongAdder[upperBounds.length + 1];
        Arrays.setAll(counts, _ -> new LongAdder());
    }

    /** For times in nanoseconds, with bounds in microseconds. */
    public static Histogram ofMicros(long... upperBounds) {
        return new Histogram(
                Arrays.stream(upperBounds).map(micros -> micros * 1_000).toArray());
    }

    public void record(long value) {
        int bucket = 0;
        while (bucket < upperBounds.length && value > upperBounds[bucket]) {
            bucket++;
        }
        counts[bucket].increment();
        sum.add(value);
    }

    public long[] upperBounds() {
        return upperBounds.clone();
    }

    /** How many values each bucket has, not cumulative. The last one is for values above every bound. */
    public long[] counts() {
        return Arrays.stream(counts).mapToLong(LongAdder::sum).toArray();
    }

    public long sum() {
        return sum.sum();
    }
}
