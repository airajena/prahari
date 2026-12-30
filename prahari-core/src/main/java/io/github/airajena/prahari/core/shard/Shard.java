package io.github.airajena.prahari.core.shard;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.queue.ConsumerParker;
import io.github.airajena.prahari.core.queue.MessageQueue;
import io.github.airajena.prahari.core.snapshot.SnapshotHeader;
import io.github.airajena.prahari.core.snapshot.SnapshotInput;
import io.github.airajena.prahari.core.snapshot.SnapshotOutput;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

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
    public static final int DEFAULT_INITIAL_KEYS = 1 << 10;

    /** A sender ends the park early; this only bounds how long idle-key sweeps can pause. */
    private static final long MAX_PARK_NANOS = TimeUnit.MILLISECONDS.toNanos(10);

    private final int id;
    private ShardState state;
    private final MessageQueue<ShardRequest> queue;
    private final FaultHooks hooks;
    private final ConsumerParker parker;
    private final ShardStats stats = new ShardStats();
    private long messages;
    private long errors;

    private volatile boolean running;
    private volatile boolean closed;
    private volatile Throwable failure;
    private volatile RuntimeException lastError;
    private volatile SnapshotOutput wantedSnapshot;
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
        this.parker = new ConsumerParker(queue);
    }

    /**
     * Hands a request to this shard without ever blocking. Call from any thread.
     *
     * @return {@code false} if the queue is full, or the shard is dead or closed: the caller should
     *     fall back at once (FR-9, FM-SHD-1)
     */
    public boolean offer(ShardRequest request) {
        hooks.beforeShardOffer(id);
        if (failure != null || closed || !queue.offer(request)) {
            return false;
        }
        parker.wake();
        return true;
    }

    /**
     * Runs one step of the shard loop: apply and answer one message, or, if the queue is empty, run
     * one eviction sweep step and copy a page for the snapshot, if one is wanted.
     *
     * <p>An exception before any counter changed fails only this message. One in the middle of an
     * update leaves the counters in an unknown state, so it is thrown on and stops the shard.
     *
     * <p>Only the owner thread may call this (or a test, when no thread runs).
     *
     * @return {@code true} if a message was processed or the snapshot is not finished
     */
    public boolean processOne() {
        ShardRequest request = queue.poll();
        if (request == null) {
            long now = System.nanoTime();
            stats.alive(now);
            state.sweepStep();
            stats.hotKeys().tick(now);
            boolean more = snapshotStep();
            stats.copyFrom(state, messages, errors);
            state.stepDone();
            return more;
        }
        long from = System.nanoTime();
        stats.alive(from);
        current = request;
        if (messages % HotKeys.SAMPLE_EVERY == 0) {
            stats.hotKeys().sample(request); // now, because the caller may use the request again once it is answered
        }
        try {
            hooks.beforeShardApply(id);
            request.complete(id, state.apply(request));
        } catch (RuntimeException e) {
            if (state.isBroken()) {
                throw e;
            }
            lastError = e;
            errors++;
            request.answer(id, ShardRequest.Reply.ERROR);
        }
        current = null;
        messages++;
        if (state.afterMessage()) {
            snapshotStep();
            stats.hotKeys().tick(from);
            stats.copyFrom(state, messages, errors);
        }
        state.stepDone();
        long end = System.nanoTime();
        stats.finished(end, end - from);
        return true;
    }

    /**
     * Asks for a snapshot of the counters. The owner thread begins it between two messages and copies one page at
     * a time, so no message waits long. Any thread may call this, but only after the snapshot before is over.
     */
    public void snapshot(SnapshotOutput out) {
        wantedSnapshot = out;
        parker.wake(); // if the shard is just falling asleep it may miss this, but it never sleeps long
    }

    private boolean snapshotStep() {
        SnapshotOutput wanted = wantedSnapshot;
        if (wanted != null) {
            wantedSnapshot = null;
            state.startSnapshot(wanted);
        }
        return state.snapshotStep();
    }

    /** Continues from a snapshot. Only before {@link #start}. */
    public void restore(SnapshotHeader header, SnapshotInput body) {
        adopt(ShardState.load(header, body, DEFAULT_INITIAL_KEYS));
    }

    /**
     * Applies an event from the journal under the number it had when it was live, then leaves the
     * counters as they were before the event in {@code request}. Only before {@link #start}.
     */
    public void replay(ShardRequest request, long shardSeq) {
        state.continueAfter(shardSeq - 1);
        request.complete(id, state.apply(request));
        state.afterMessage();
    }

    ShardState state() {
        return state;
    }

    /** Continues from another shard's state. Only before {@link #start}. */
    synchronized void adopt(ShardState replayed) {
        if (thread != null) {
            throw new IllegalStateException("shard " + id + " already started");
        }
        state = replayed;
        stats.copyFrom(state, messages, errors);
    }

    /** Starts the owner thread. */
    public synchronized void start() {
        if (thread != null) {
            throw new IllegalStateException("shard " + id + " already started");
        }
        running = true;
        // Everybody waits for the shards, so they go before other threads when the processor is short.
        // Without this, up to 800 of the first requests after a start ran into the time limit (09 §7.3).
        // Java on Linux ignores priorities unless it is told otherwise.
        thread = Thread.ofPlatform()
                .name("prahari-shard-" + id)
                .priority(Thread.MAX_PRIORITY)
                .daemon(true)
                .start(this::loop);
    }

    private void loop() {
        while (running) {
            if (!step()) {
                parker.awaitWork(MAX_PARK_NANOS);
            }
        }
        while (step()) {
            // drain what was queued before close, so those callers still get answers
        }
    }

    /**
     * What the owner thread does over and over: {@link #processOne}, and if that throws, the shard is dead
     * (FM-SHD-1). Its counters are then never touched again. It only tells everyone still waiting, so
     * callers fall back at once and their records get finished.
     *
     * @return {@code true} if a message was answered or the snapshot is not finished
     */
    public boolean step() {
        if (failure != null) {
            ShardRequest request = queue.poll();
            if (request != null) {
                request.answer(id, ShardRequest.Reply.DEAD);
            }
            return request != null;
        }
        try {
            return processOne();
        } catch (Throwable t) {
            failure = t;
            stats.ended();
            if (current != null) {
                current.answer(id, ShardRequest.Reply.DEAD);
            }
            return true;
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
            parker.stop();
            try {
                thread.join();
                stats.ended();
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

    /** {@code true} if this shard will not answer any more, because it died or was closed. */
    public boolean isStopped() {
        return failure != null || closed;
    }

    /** What killed the owner thread, or {@code null}. */
    public Throwable failure() {
        return failure;
    }

    /** The latest exception that failed a single message without harming the shard, or {@code null}. */
    public RuntimeException lastError() {
        return lastError;
    }

    /** Safe from any thread. */
    public ShardStats stats() {
        return stats;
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
