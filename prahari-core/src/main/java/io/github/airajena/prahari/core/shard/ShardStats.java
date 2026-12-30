package io.github.airajena.prahari.core.shard;

import io.github.airajena.prahari.core.stats.Histogram;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * What a shard tells the outside about itself. Its counters belong to the owner thread, so nobody else may
 * look at them. Instead the owner copies a few numbers here: whenever it has nothing to do, and every 16
 * messages when it is busy. Any thread may read them.
 */
public final class ShardStats {

    private static final long NOT_RUNNING = Long.MIN_VALUE;

    private final Histogram serviceNanos = Histogram.ofMicros(1, 5, 10, 50, 100, 500, 1_000, 5_000);
    private final AtomicLong lastSign = new AtomicLong(NOT_RUNNING);
    private final AtomicLong messages = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicLong keys = new AtomicLong();
    private final AtomicLong evictions = new AtomicLong();
    private final AtomicLong distinctSkips = new AtomicLong();
    private final AtomicLong outOfWindowDrops = new AtomicLong();
    private final AtomicLong distinctPoolMisses = new AtomicLong();
    private final LongAdder lateReplies = new LongAdder();
    private final HotKeys hotKeys = new HotKeys();

    // Only the owner writes these, so it needs no atomic operation, just a write that others will see.

    /** The owner is here, and has just begun a message or found none. */
    void alive(long nowNanos) {
        lastSign.setOpaque(nowNanos);
    }

    void finished(long nowNanos, long tookNanos) {
        lastSign.setOpaque(nowNanos);
        serviceNanos.record(tookNanos);
    }

    /** The owner died or was told to stop. */
    void ended() {
        lastSign.setOpaque(NOT_RUNNING);
    }

    void copyFrom(ShardState state, long messageCount, long errorCount) {
        messages.setOpaque(messageCount);
        errors.setOpaque(errorCount);
        sequence.setOpaque(state.shardSeq());
        keys.setOpaque(state.keyCount());
        evictions.setOpaque(state.evictions());
        distinctSkips.setOpaque(state.distinctSkips());
        outOfWindowDrops.setOpaque(state.outOfWindowDrops());
        distinctPoolMisses.setOpaque(state.distinctPoolMisses());
    }

    /** A request thread had to answer without this shard. */
    public void replyWasLate() {
        lateReplies.increment();
    }

    HotKeys hotKeys() {
        return hotKeys;
    }

    /** The keys that most of the messages were about in the last full 10 seconds, the hottest first (FR-56). */
    public List<HotKey> hottestKeys() {
        return hotKeys.latest();
    }

    /** How long each message took. */
    public Histogram serviceNanos() {
        return serviceNanos;
    }

    /**
     * How long the owner thread has given no sign of life, or 0 if it isn't running. A shard with nothing to do gives
     * one every few milliseconds. So this is large if the thread hangs, no matter where (FM-SHD-2).
     */
    public long silentNanos() {
        long last = lastSign.getOpaque();
        return last == NOT_RUNNING ? 0 : Math.max(0, System.nanoTime() - last);
    }

    /** Messages handled since the start, not counting the replay of the journal. */
    public long messages() {
        return messages.getOpaque();
    }

    /** Messages that failed before any counter changed. */
    public long errors() {
        return errors.getOpaque();
    }

    /** The last {@code shardSeq}. */
    public long sequence() {
        return sequence.getOpaque();
    }

    public long keys() {
        return keys.getOpaque();
    }

    public long evictions() {
        return evictions.getOpaque();
    }

    /** Values that a distinct counter did not count because it was at its cap (FR-21). */
    public long distinctSkips() {
        return distinctSkips.getOpaque();
    }

    /** Events that a counter ignored because they were older than its whole window. */
    public long outOfWindowDrops() {
        return outOfWindowDrops.getOpaque();
    }

    public long distinctPoolMisses() {
        return distinctPoolMisses.getOpaque();
    }

    /** Replies that were not there at the deadline. */
    public long lateReplies() {
        return lateReplies.sum();
    }
}
