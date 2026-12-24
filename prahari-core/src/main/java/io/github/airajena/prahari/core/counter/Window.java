package io.github.airajena.prahari.core.counter;

/**
 * A sliding time window, stored as a ring of {@link #BUCKETS} buckets.
 *
 * <p>Precision is one bucket: a window reads between 11 and 12 buckets of history depending on
 * how far into the newest bucket the read happens. See ADR-010 for why 12 buckets.
 */
public enum Window {
    ONE_MINUTE("1m", 5_000_000L),
    ONE_HOUR("1h", 300_000_000L),
    ONE_DAY("24h", 7_200_000_000L);

    /** Buckets per window. Every window uses the same count, so precision is 1/12 of the window. */
    public static final int BUCKETS = 12;

    private final String label;
    private final long bucketMicros;

    Window(String label, long bucketMicros) {
        this.label = label;
        this.bucketMicros = bucketMicros;
    }

    /** The label used in the rule language, such as {@code 1h}. */
    public String label() {
        return label;
    }

    public long bucketMicros() {
        return bucketMicros;
    }

    public long lengthMicros() {
        return bucketMicros * BUCKETS;
    }

    /**
     * The absolute bucket number for a timestamp. Buckets line up with multiples of the bucket size
     * counted from the Unix epoch.
     */
    public long bucketOf(long epochMicros) {
        return Math.floorDiv(epochMicros, bucketMicros);
    }

    /** Ring position of an absolute bucket number. */
    static int ringPosition(long bucket) {
        return Math.floorMod(bucket, BUCKETS);
    }
}
