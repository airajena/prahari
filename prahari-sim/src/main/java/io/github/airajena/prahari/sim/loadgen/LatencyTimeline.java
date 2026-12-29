package io.github.airajena.prahari.sim.loadgen;

import java.time.Duration;
import org.HdrHistogram.ConcurrentHistogram;
import org.HdrHistogram.Histogram;

/**
 * Times measured during a run, kept apart by when in the run they belong, so that the warm-up can be left
 * out and the rest can be shown over time. Any thread may record.
 */
public final class LatencyTimeline {

    /** Longer runs get longer slots, so that memory stays small. */
    private static final int MAX_SLOTS = 120;

    private final long slotNanos;
    private final int warmUpSlots;
    private final Histogram[] slots;

    /** Without a warm-up and without parts. */
    LatencyTimeline() {
        this(Duration.ofSeconds(1), Duration.ZERO);
    }

    /** @param warmUp left out of {@link #measured}; whole seconds */
    public LatencyTimeline(Duration run, Duration warmUp) {
        long seconds = Math.max(1, run.toSeconds());
        long perSlot = Math.ceilDiv(seconds, MAX_SLOTS);
        slotNanos = Duration.ofSeconds(perSlot).toNanos();
        warmUpSlots = Math.toIntExact(Math.ceilDiv(warmUp.toSeconds(), perSlot));
        slots = new Histogram[Math.toIntExact(Math.ceilDiv(seconds, perSlot))];
        if (warmUpSlots >= slots.length) {
            throw new IllegalArgumentException("nothing is left after a warm-up of " + warmUp + " in a run of " + run);
        }
        for (int i = 0; i < slots.length; i++) {
            slots[i] = new ConcurrentHistogram(3);
        }
    }

    /** @param atNanos when it belongs, counted from the start of the run */
    public void record(long atNanos, long nanos) {
        slots[slotOf(atNanos)].recordValue(Math.max(0, nanos));
    }

    public boolean isWarmUp(long atNanos) {
        return slotOf(atNanos) < warmUpSlots;
    }

    private int slotOf(long atNanos) {
        return Math.clamp(atNanos / slotNanos, 0, slots.length - 1);
    }

    /** Everything after the warm-up. */
    public Histogram measured() {
        Histogram all = new Histogram(3);
        for (int i = warmUpSlots; i < slots.length; i++) {
            all.add(slots[i]);
        }
        return all;
    }

    /** Number of parts, warm-up included. */
    public int size() {
        return slots.length;
    }

    /** One part, normally one second. */
    public Histogram slot(int index) {
        return slots[index];
    }

    public Duration slotLength() {
        return Duration.ofNanos(slotNanos);
    }
}
