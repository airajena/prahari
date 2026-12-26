package io.github.airajena.prahari.core.shard;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.queue.MessageQueue;
import java.lang.invoke.VarHandle;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * One shard: a counter state, the bounded queue in front of it, and the single platform thread
 * that owns both.
 *
 * <p>Only the owner thread touches the counters, so no locks are needed and "read then add" is one
 * atomic step (ADR-003). Request threads talk to it only through {@link #offer}.
 *
 * <p>The loop is: take a message, read and add its keys, reply, and every so often check a few
 * slots for idle keys. When there is no work it spins briefly, then parks until a sender wakes it. The
 * loop never blocks on I/O or locks, never logs, and allocates nothing per message (NFR-7).
 *
 * <p>Tests can skip the thread entirely and drive the shard step by step with {@link #processOne}.
 */
public final class Shard implements AutoCloseable {

    /** Default initial keys per counter table; tables grow as needed. */
    public static final int DEFAULT_INITIAL_KEYS = 1 << 14;

    private static final int IDLE_SPINS = 100;
    private static final int IDLE_YIELDS = 10;

    /** A sender ends the park early; this only bounds how long idle-key sweeps can pause. */
    private static final long MAX_PARK_NANOS = TimeUnit.MILLISECONDS.toNanos(10);

    private final int id;
    private final ShardState state;
    private final MessageQueue<ShardRequest> queue;
    private final FaultHooks hooks;

    private volatile boolean running;
    private volatile boolean closed;
    private volatile boolean parked;
    private volatile Throwable failure;
    private volatile RuntimeException lastError;
    private ShardRequest current;
    private volatile Thread thread;

    public Shard(int id, CounterLayout layout, MessageQueue<ShardRequest> queue) {
        this(id, layout, queue, FaultHooks.NONE);
    }

    public Shard(int id, CounterLayout layout, MessageQueue<ShardRequest> queue, FaultHooks hooks) {
        this.id = id;
        this.state = new ShardState(layout, DEFAULT_INITIAL_KEYS);
        this.queue = Objects.requireNonNull(queue, "queue");
        this.hooks = Objects.requireNonNull(hooks, "hooks");
    }

    /**
     * Hands a request to this shard without ever blocking. Call from any thread.
     *
     * @return {@code false} if the queue is full, or the shard is dead or closed: the caller should
     *     fall back at once (FR-9, FM-SHD-1)
     */
    public boolean offer(ShardRequest request) {
        if (failure != null || closed || !queue.offer(request)) {
            return false;
        }
        VarHandle.fullFence(); // the message must be visible before we look at the flag; see waitForWork
        if (parked) {
            parked = false; // one wake-up is enough
            LockSupport.unpark(thread);
        }
        return true;
    }

    /**
     * Runs one step of the shard loop: apply and answer one message, or, if the queue is empty, run
     * one eviction sweep step.
     *
     * <p>An exception before any counter changed fails only this message. One in the middle of an
     * update leaves the counters in an unknown state, so it is thrown on and stops the shard.
     *
     * <p>Only the owner thread may call this (or a test, when no thread runs).
     *
     * @return {@code true} if a message was processed
     */
    public boolean processOne() {
        ShardRequest request = queue.poll();
        if (request == null) {
            state.sweepStep();
            return false;
        }
        current = request;
        try {
            hooks.beforeShardApply(id);
            request.complete(id, state.apply(request));
        } catch (RuntimeException e) {
            if (state.isBroken()) {
                throw e;
            }
            lastError = e;
            request.answer(id, ShardRequest.Reply.ERROR);
        }
        current = null;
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
                if (!processOne()) {
                    waitForWork();
                }
            }
            while (processOne()) {
                // drain what was queued before close, so those callers still get answers
            }
        } catch (Throwable t) {
            failure = t;
            answerAsDead();
        }
    }

    /**
     * Spins and yields for a few microseconds, then parks until {@link #offer} wakes this thread.
     *
     * <p>Sleeping for a fixed short time instead would be simpler, but Windows rounds even a 1 µs park
     * up to a millisecond or more, which every message to a quiet shard would then pay. No wake-up can
     * be missed: this thread raises the flag and then looks at the queue, a sender fills the queue and
     * then looks at the flag, and with a full fence in between at least one of them sees the other.
     */
    private void waitForWork() {
        for (int i = 0; i < IDLE_SPINS + IDLE_YIELDS; i++) {
            if (queue.size() > 0) {
                return;
            }
            if (i < IDLE_SPINS) {
                Thread.onSpinWait();
            } else {
                Thread.yield();
            }
        }
        parked = true;
        VarHandle.fullFence();
        if (queue.size() == 0 && running) {
            LockSupport.parkNanos(this, MAX_PARK_NANOS);
        }
        parked = false;
    }

    /**
     * The shard is dead (FM-SHD-1): its counters are never touched again. The thread stays only to
     * tell everyone still waiting, so callers fall back at once and their records get finished.
     */
    private void answerAsDead() {
        if (current != null) {
            current.answer(id, ShardRequest.Reply.DEAD);
        }
        while (true) {
            ShardRequest request = queue.poll();
            if (request != null) {
                request.answer(id, ShardRequest.Reply.DEAD);
            } else if (running) {
                waitForWork();
            } else {
                return;
            }
        }
    }

    /**
     * Stops the owner thread after it answers every message already queued. Callers must have stopped
     * offering: a message offered while this runs may never be answered.
     */
    @Override
    public synchronized void close() {
        closed = true;
        running = false;
        if (thread != null) {
            LockSupport.unpark(thread);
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

    /** The latest exception that failed a single message without harming the shard, or {@code null}. */
    public RuntimeException lastError() {
        return lastError;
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
