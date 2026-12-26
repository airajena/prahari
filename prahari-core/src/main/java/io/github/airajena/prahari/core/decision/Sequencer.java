package io.github.airajena.prahari.core.decision;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Hands out global sequence numbers, which double as decision IDs. Each boot starts at the larger of
 * the last journaled number + 1 and the current time in microseconds, so an ID is never used twice,
 * even for decisions a crash lost before they reached the journal.
 */
public final class Sequencer {

    private final ReceiveClock clock;
    private final AtomicLong next;

    /** @param lastJournaledSeq the last sequence number in the journal, or 0 for none */
    public Sequencer(ReceiveClock clock, long lastJournaledSeq) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.next = new AtomicLong(Math.max(lastJournaledSeq + 1, clock.nowMicros()));
    }

    public long next() {
        return next.getAndIncrement();
    }

    public ReceiveClock clock() {
        return clock;
    }
}
