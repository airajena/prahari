package io.github.airajena.prahari.core.queue;

/**
 * A bounded queue with many producers and one consumer (MPSC).
 *
 * <p>Each shard has one: request threads offer messages, the shard's owner thread polls them.
 * {@link #offer} never blocks. A full queue answers {@code false} at once, which is what lets
 * Prahari shed load with a fallback decision instead of making payments wait (FR-9).
 */
public interface MessageQueue<E> {

    /**
     * Adds a message if there is room. Safe to call from any number of threads.
     *
     * @return {@code false} if the queue is full; the message was not added
     */
    boolean offer(E message);

    /**
     * Removes the oldest message. Only the single consumer thread may call this.
     *
     * @return the message, or {@code null} if the queue is empty
     */
    E poll();

    int capacity();

    /** Number of queued messages. Approximate while producers are active. */
    int size();
}
