package io.github.airajena.prahari.core.queue;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Objects;

/**
 * A bounded, lock-free ring buffer for many producers and one consumer.
 *
 * <p><b>How it works.</b> Slots live in a power-of-two array, so {@code index & mask} replaces a
 * slow modulo. Two counters only ever grow: {@code producerIndex} (next slot to claim) and {@code
 * consumerIndex} (next slot to read).
 *
 * <ol>
 *   <li>A producer claims slot {@code p} with a compare-and-set on {@code producerIndex}. Only one
 *       producer can win each {@code p}, so no two producers write the same slot.
 *   <li>After winning, it publishes the message into the slot with a <em>release</em> write.
 *   <li>The consumer reads slot {@code consumerIndex} with an <em>acquire</em> read. Release/acquire
 *       pairing guarantees that if the consumer sees the message reference, it also sees every
 *       field the producer wrote into the message before publishing it.
 *   <li>The consumer clears the slot, then advances {@code consumerIndex} with a release write, so
 *       a producer that later sees the new index also sees the cleared slot.
 * </ol>
 *
 * <p><b>The gap between claim and publish.</b> A producer may have claimed slot {@code p} but not
 * yet written it. The consumer then finds {@code null} even though {@code producerIndex > p}. It
 * must not treat that as "empty" (later slots may already be filled, and skipping would lose
 * order), so it spins briefly until the message appears.
 *
 * <p><b>Full check without hammering the consumer's cache line.</b> Producers keep {@code
 * producerLimit}, a cached {@code consumerIndex + capacity}. They only read the real {@code
 * consumerIndex} when they reach the cached limit.
 *
 * <p><b>False sharing.</b> The three hot counters are written by different threads. If two of them
 * shared a 64-byte cache line, every write by one thread would invalidate the line for the others
 * even though they touch different fields. The padding classes below keep each counter on its own
 * line (HotSpot lays out superclass fields before subclass fields).
 */
public final class MpscRingBuffer<E> extends RingConsumerIndexPad implements MessageQueue<E> {

    private static final VarHandle ELEMENTS = MethodHandles.arrayElementVarHandle(Object[].class);

    private final Object[] buffer;
    private final int mask;
    private final int capacity;

    public MpscRingBuffer(int capacity) {
        if (capacity < 2 || Integer.bitCount(capacity) != 1) {
            throw new IllegalArgumentException("capacity must be a power of two ≥ 2, was " + capacity);
        }
        this.capacity = capacity;
        this.mask = capacity - 1;
        this.buffer = new Object[capacity];
        this.producerLimit = capacity;
    }

    @Override
    public boolean offer(E message) {
        Objects.requireNonNull(message, "message");
        long limit = (long) PRODUCER_LIMIT.getAcquire(this);
        long p;
        do {
            p = (long) PRODUCER_INDEX.getVolatile(this);
            if (p >= limit) {
                long c = (long) CONSUMER_INDEX.getVolatile(this);
                limit = c + capacity;
                if (p >= limit) {
                    return false; // full
                }
                PRODUCER_LIMIT.setRelease(this, limit);
            }
        } while (!PRODUCER_INDEX.compareAndSet(this, p, p + 1));
        ELEMENTS.setRelease(buffer, (int) (p & mask), message);
        return true;
    }

    @Override
    @SuppressWarnings("unchecked")
    public E poll() {
        long c = consumerIndex; // only this thread writes it, so it is always up to date here
        int index = (int) (c & mask);
        Object message = ELEMENTS.getAcquire(buffer, index);
        if (message == null) {
            if (c == (long) PRODUCER_INDEX.getVolatile(this)) {
                return null; // really empty
            }
            // A producer claimed this slot but hasn't published yet. Wait for it to keep order.
            do {
                Thread.onSpinWait();
                message = ELEMENTS.getAcquire(buffer, index);
            } while (message == null);
        }
        ELEMENTS.setOpaque(buffer, index, null);
        CONSUMER_INDEX.setRelease(this, c + 1);
        return (E) message;
    }

    @Override
    public int capacity() {
        return capacity;
    }

    @Override
    public int size() {
        long c = (long) CONSUMER_INDEX.getVolatile(this);
        long p = (long) PRODUCER_INDEX.getVolatile(this);
        return (int) Math.max(0, Math.min(capacity, p - c));
    }
}

// ---- Padding hierarchy: each hot field sits between at least 128 bytes of unused longs. ----

@SuppressWarnings("unused")
abstract class RingPad0 {
    long a00, a01, a02, a03, a04, a05, a06, a07, a08, a09, a10, a11, a12, a13, a14, a15;
}

abstract class RingProducerIndex extends RingPad0 {
    static final VarHandle PRODUCER_INDEX;

    static {
        try {
            PRODUCER_INDEX = MethodHandles.lookup().findVarHandle(RingProducerIndex.class, "producerIndex", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    volatile long producerIndex;
}

@SuppressWarnings("unused")
abstract class RingPad1 extends RingProducerIndex {
    long b00, b01, b02, b03, b04, b05, b06, b07, b08, b09, b10, b11, b12, b13, b14, b15;
}

abstract class RingProducerLimit extends RingPad1 {
    static final VarHandle PRODUCER_LIMIT;

    static {
        try {
            PRODUCER_LIMIT = MethodHandles.lookup().findVarHandle(RingProducerLimit.class, "producerLimit", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    volatile long producerLimit;
}

@SuppressWarnings("unused")
abstract class RingPad2 extends RingProducerLimit {
    long c00, c01, c02, c03, c04, c05, c06, c07, c08, c09, c10, c11, c12, c13, c14, c15;
}

abstract class RingConsumerIndex extends RingPad2 {
    static final VarHandle CONSUMER_INDEX;

    static {
        try {
            CONSUMER_INDEX = MethodHandles.lookup().findVarHandle(RingConsumerIndex.class, "consumerIndex", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    volatile long consumerIndex;
}

@SuppressWarnings("unused")
abstract class RingConsumerIndexPad extends RingConsumerIndex {
    long d00, d01, d02, d03, d04, d05, d06, d07, d08, d09, d10, d11, d12, d13, d14, d15;
}
