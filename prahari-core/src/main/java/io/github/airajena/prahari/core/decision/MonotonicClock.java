package io.github.airajena.prahari.core.decision;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * A receive clock that never goes backwards, whatever the computer's wall clock does (07 §12).
 *
 * <p>It starts at the wall-clock time, or just after the newest journaled event if that is later, and
 * then counts with {@link System#nanoTime()}. Every 10 seconds it compares itself with the wall
 * clock. If it is behind, it catches up by at most 100 ms, so a wall clock that jumps ahead cannot
 * empty the 1-minute counters at once. If it is ahead, it waits for the wall clock to catch up.
 */
public final class MonotonicClock implements ReceiveClock {

    static final long CHECK_EVERY_NANOS = 10_000_000_000L;
    static final long MAX_STEP_MICROS = 100_000L;

    private final LongSupplier wallMicros;
    private final LongSupplier nanoTime;
    private final long startNanos;
    private final AtomicLong anchorMicros;
    private final AtomicLong nextCheckNanos;

    /** @param newestJournaledMicros receive time of the newest journaled event, or 0 for none */
    public MonotonicClock(long newestJournaledMicros) {
        this(newestJournaledMicros, () -> ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now()), System::nanoTime);
    }

    MonotonicClock(long newestJournaledMicros, LongSupplier wallMicros, LongSupplier nanoTime) {
        this.wallMicros = wallMicros;
        this.nanoTime = nanoTime;
        this.startNanos = nanoTime.getAsLong();
        this.anchorMicros = new AtomicLong(Math.max(wallMicros.getAsLong(), newestJournaledMicros + 1));
        this.nextCheckNanos = new AtomicLong(CHECK_EVERY_NANOS);
    }

    @Override
    public long nowMicros() {
        long elapsed = nanoTime.getAsLong() - startNanos;
        long due = nextCheckNanos.get();
        if (elapsed >= due && nextCheckNanos.compareAndSet(due, elapsed + CHECK_EVERY_NANOS)) {
            long behind = wallMicros.getAsLong() - (anchorMicros.get() + elapsed / 1_000);
            if (behind > 0) {
                anchorMicros.addAndGet(Math.min(behind, MAX_STEP_MICROS));
            }
        }
        return anchorMicros.get() + elapsed / 1_000;
    }

    /** How far this clock is ahead of the wall clock (negative: behind). For the skew metric. */
    public long skewMicros() {
        return nowMicros() - wallMicros.getAsLong();
    }
}
