package io.github.airajena.prahari.core.queue;

/** The three shard queue implementations compared in the benchmark plan. */
public enum QueueType {
    /** JDK {@code ArrayBlockingQueue}: one lock shared by producers and the consumer. */
    ARRAY_BLOCKING,
    /** JCTools {@code MpscArrayQueue}: the lock-free reference implementation. */
    JCTOOLS,
    /** Prahari's own bounded lock-free MPSC ring buffer. */
    PRAHARI_RING;

    /** Chosen in M2: as fast as JCTools within error, and no {@code sun.misc.Unsafe} (09 §7.2). */
    public static final QueueType DEFAULT = PRAHARI_RING;

    /** Creates a queue. Capacity must be a power of two so every implementation holds exactly that many. */
    public <E> MessageQueue<E> create(int capacity) {
        if (capacity < 2 || Integer.bitCount(capacity) != 1) {
            throw new IllegalArgumentException("capacity must be a power of two ≥ 2, was " + capacity);
        }
        return switch (this) {
            case ARRAY_BLOCKING -> new ArrayBlockingMessageQueue<>(capacity);
            case JCTOOLS -> new JcToolsMessageQueue<>(capacity);
            case PRAHARI_RING -> new MpscRingBuffer<>(capacity);
        };
    }
}
