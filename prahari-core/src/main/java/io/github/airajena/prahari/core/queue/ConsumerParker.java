package io.github.airajena.prahari.core.queue;

import java.lang.invoke.VarHandle;
import java.util.concurrent.locks.LockSupport;

/**
 * Lets the single consumer of a {@link MessageQueue} sleep while the queue is empty, and lets
 * producers wake it.
 *
 * <p>Sleeping for a fixed short time instead would be simpler, but Windows rounds even a 1 µs park up
 * to a millisecond or more, which every message to a quiet consumer would then pay. No wake-up can be
 * missed: the consumer raises the flag and then looks at the queue, a producer fills the queue and
 * then looks at the flag, and with a full fence in between at least one of them sees the other.
 */
public final class ConsumerParker {

    private static final int SPINS = 100;
    private static final int YIELDS = 10;

    private final MessageQueue<?> queue;
    private volatile Thread sleeper;
    private volatile boolean stopped;

    public ConsumerParker(MessageQueue<?> queue) {
        this.queue = queue;
    }

    /**
     * Consumer side: spins and yields for a few microseconds, then parks until a producer calls {@link
     * #wake}, {@link #stop} is called or {@code maxNanos} pass. Returns at once if there is work.
     */
    public void awaitWork(long maxNanos) {
        for (int i = 0; i < SPINS + YIELDS; i++) {
            if (queue.size() > 0) {
                return;
            }
            if (i < SPINS) {
                Thread.onSpinWait();
            } else {
                Thread.yield();
            }
        }
        sleeper = Thread.currentThread();
        VarHandle.fullFence();
        if (queue.size() == 0 && !stopped) {
            LockSupport.parkNanos(this, maxNanos);
        }
        sleeper = null;
    }

    /** Producer side: call after each successful offer. Cheap unless the consumer is parked. */
    public void wake() {
        VarHandle.fullFence(); // the message must be visible before we look for a sleeper
        Thread t = sleeper;
        if (t != null) {
            sleeper = null; // one wake-up is enough
            LockSupport.unpark(t);
        }
    }

    /** Wakes the consumer and keeps it from parking again, so it can notice that it should finish. */
    public void stop() {
        stopped = true;
        wake();
    }
}
