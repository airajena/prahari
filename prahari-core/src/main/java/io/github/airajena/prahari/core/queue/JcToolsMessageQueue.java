package io.github.airajena.prahari.core.queue;

import org.jctools.queues.MpscArrayQueue;

/** Reference: JCTools' well-tested lock-free {@link MpscArrayQueue}. */
final class JcToolsMessageQueue<E> implements MessageQueue<E> {

    private final MpscArrayQueue<E> queue;

    JcToolsMessageQueue(int capacity) {
        this.queue = new MpscArrayQueue<>(capacity);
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
        return queue.capacity();
    }

    @Override
    public int size() {
        return queue.size();
    }
}
