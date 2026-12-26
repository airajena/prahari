package io.github.airajena.prahari.core.decision;

/**
 * Gives each request its receive time, which is the event time for every counter. Production uses
 * {@link MonotonicClock}; tests use a clock they move by hand.
 *
 * <p>Deadlines never use this clock. They use {@link System#nanoTime()} (FM-CLK-4).
 */
@FunctionalInterface
public interface ReceiveClock {

    /** Epoch microseconds. Must never go backwards. */
    long nowMicros();
}
