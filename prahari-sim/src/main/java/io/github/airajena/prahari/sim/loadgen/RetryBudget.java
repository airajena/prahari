package io.github.airajena.prahari.sim.loadgen;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stops retries while most calls fail. Retries help against a rare lost call. When a server is overloaded,
 * they triple its load and keep it from ever recovering.
 *
 * <p>The budget starts full at 100. A failed attempt costs 1, an answer earns 0.1, and retries are allowed
 * while more than half is left. So up to about one call in ten may fail for ever without ending retries.
 */
final class RetryBudget {

    private static final int FULL = 1_000;
    private static final int COST = 10;

    /** In tenths. */
    private final AtomicInteger left = new AtomicInteger(FULL);

    void answered() {
        if (left.get() < FULL) {
            left.updateAndGet(n -> Math.min(FULL, n + 1));
        }
    }

    /** Counts a failed attempt. {@code false}: do not try again. */
    boolean failed() {
        return left.updateAndGet(n -> Math.max(0, n - COST)) > FULL / 2;
    }
}
