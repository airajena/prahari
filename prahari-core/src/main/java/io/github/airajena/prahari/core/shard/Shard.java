package io.github.airajena.prahari.core.shard;

import io.github.airajena.prahari.core.queue.MessageQueue;
import java.util.Objects;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.IdleStrategy;

/**
 * One shard: a counter state, the bounded queue in front of it, and the single platform thread
 * that owns both.
 *
 * <p>Only the owner thread touches the counters, so no locks are needed and "read then add" is one
 * atomic step (ADR-003). Request threads talk to it only through {@link #offer}.
 *
 * <p>The loop is: take a message, read and add its keys, reply, and every so often check a few
 * slots for idle keys. When there is no work the idle strategy spins, then yields, then parks. The
 * loop never blocks on I/O or locks, never logs, and allocates nothing per message (NFR-7).
 *
 * <p>Tests can skip the thread entirely and drive the shard step by step with {@link #processOne}.
 */
public final class Shard implements AutoCloseable {

    /** Default initial keys per counter table; tables grow as needed. */
    public static final int DEFAULT_INITIAL_KEYS = 1 << 14;

    private final int id;
    private final ShardState state;
    private final MessageQueue<ShardRequest> queue;
    private final IdleStrategy idle;

    private volatile boolean running;
    private volatile Throwable failure;
    private Thread thread;

    public Shard(int id, CounterLayout layout, MessageQueue<ShardRequest> queue, IdleStrategy idle) {
        this.id = id;
        this.state = new ShardState(layout, DEFAULT_INITIAL_KEYS);
        this.queue = Objects.requireNonNull(queue, "queue");
        this.idle = Objects.requireNonNull(idle, "idle");
    }

    /**
     * Spin up to 100 times, yield up to 10 times, then park for 1 µs doubling up to 100 µs. A busy
     * shard reacts in nanoseconds; an idle one costs little CPU and wakes within 100 µs.
     */
    public static IdleStrategy defaultIdleStrategy() {
        return new BackoffIdleStrategy(100, 10, 1_000, 100_000);
    }

    /**
     * Hands a request to this shard without ever blocking. Call from any thread.
     *
     * @return {@code false} if the queue is full: the caller should fall back (FR-9)
     * @throws IllegalArgumentException if the request is too small for this shard's counters
     */
    public boolean offer(ShardRequest request) {
        state.checkFits(request);
        return queue.offer(request);
    }

    /**
     * Runs one step of the shard loop: apply and answer one message, or, if the queue is empty, run
     * one eviction sweep step. Only the owner thread may call this (or a test, when no thread runs).
     *
     * @return {@code true} if a message was processed
     */
    public boolean processOne() {
        ShardRequest request = queue.poll();
        if (request == null) {
            state.sweepStep();
            return false;
        }
        long seq = state.apply(request);
        request.complete(id, seq);
        state.afterMessage();
        return true;
    }

    /** Starts the owner thread. */
    public synchronized void start() {
        if (thread != null) {
            throw new IllegalStateException("shard " + id + " already started");
        }
        running = true;
        thread = Thread.ofPlatform().name("prahari-shard-" + id).daemon(true).start(this::loop);
    }

    private void loop() {
        try {
            while (running) {
                idle.idle(processOne() ? 1 : 0);
            }
            while (processOne()) {
                // drain what was queued before close, so those callers still get answers
            }
        } catch (Throwable t) {
            failure = t; // the shard is dead; callers time out and fall back (FM-SHD-1)
        }
    }

    /** Stops the owner thread after it answers every message already queued. */
    @Override
    public synchronized void close() {
        running = false;
        if (thread != null) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public int id() {
        return id;
    }

    /** {@code true} while the owner thread runs normally. */
    public boolean isAlive() {
        Thread t = thread;
        return t != null && t.isAlive() && failure == null;
    }

    /** What killed the owner thread, or {@code null}. */
    public Throwable failure() {
        return failure;
    }

    /** Messages waiting. Approximate; safe from any thread. */
    public int queueSize() {
        return queue.size();
    }

    public int queueCapacity() {
        return queue.capacity();
    }

    /** The last {@code shardSeq} applied. Read only from the owner, a test driving {@link #processOne}, or after close. */
    public long shardSeq() {
        return state.shardSeq();
    }

    /** Keys held across all tables. Same thread rule as {@link #shardSeq}. */
    public int keyCount() {
        return state.keyCount();
    }
}
