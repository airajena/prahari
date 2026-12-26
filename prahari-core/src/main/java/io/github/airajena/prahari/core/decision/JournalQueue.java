package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.queue.MessageQueue;
import io.github.airajena.prahari.core.queue.QueueType;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The bounded hand-off from request threads to the single journal thread.
 *
 * <p>A request reserves its slot before it touches any counter and fills the slot when its record is
 * complete. So a full journal turns requests away early, and once counters have changed there is
 * always room for the record: no event that changed a counter is ever missing from the journal.
 */
public final class JournalQueue {

    private final MessageQueue<DecisionRecord> queue;
    private final Semaphore freeSlots;
    private final AtomicInteger unfinished = new AtomicInteger();
    private final FaultHooks hooks;

    JournalQueue(QueueType type, int capacity, FaultHooks hooks) {
        this.queue = type.create(capacity);
        this.freeSlots = new Semaphore(capacity);
        this.hooks = Objects.requireNonNull(hooks, "hooks");
    }

    /** Takes a slot without waiting. {@code false} if there is none. */
    boolean reserve() {
        if (!freeSlots.tryAcquire()) {
            return false;
        }
        unfinished.incrementAndGet();
        return true;
    }

    /** Fills a reserved slot. */
    void publish(DecisionRecord record) {
        if (!queue.offer(record)) {
            throw new IllegalStateException("journal queue full despite a reserved slot");
        }
        unfinished.decrementAndGet();
    }

    /** Gives a reserved slot back unused. */
    void cancel() {
        freeSlots.release();
        unfinished.decrementAndGet();
    }

    /** Takes the oldest record, or {@code null} if there is none. Only the journal thread may call this. */
    public DecisionRecord poll() {
        hooks.beforeJournalTake();
        DecisionRecord record = queue.poll();
        if (record != null) {
            freeSlots.release();
        }
        return record;
    }

    /** Slots reserved by decisions whose record is not complete yet. */
    public int unfinished() {
        return unfinished.get();
    }

    public int freeSlots() {
        return freeSlots.availablePermits();
    }
}
