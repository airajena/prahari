package io.github.airajena.prahari.core.queue;

import java.util.concurrent.ArrayBlockingQueue;

/** Baseline: the JDK's lock-based {@link ArrayBlockingQueue}, used only through its non-blocking methods. */
final class ArrayBlockingMessageQueue<E> implements MessageQueue<E> {

    private final ArrayBlockingQueue<E> queue;
    private final int capacity;

    ArrayBlockingMessageQueue(int capacity) {
        this.queue = new ArrayBlockingQueue<>(capacity);
        this.capacity = capacity;
    }

    @Override
    public boolean offer(E message) {
        return queue.offer(message);
    }

    @Override
    public E poll() {
        return queue.poll();
    }

    @Override
    public int capacity() {
        return capacity;
    }

    @Override
    public int size() {
        return queue.size();
    }
}
