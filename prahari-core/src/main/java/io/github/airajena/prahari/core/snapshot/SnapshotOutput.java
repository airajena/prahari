package io.github.airajena.prahari.core.snapshot;

import io.github.airajena.prahari.core.queue.MessageQueue;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.shard.CounterLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * One snapshot on its way from a shard to the thread that writes the file (06 §6.1).
 *
 * <p>The shard puts the counters into chunks of memory and hands each full one over. It never waits: if the
 * other side is slow, more chunks are made. All of a shard's counters take a few dozen bytes per key.
 */
public final class SnapshotOutput {

    /** How far the shard is. */
    public enum State {
        /** The shard has not started. */
        WAITING,
        COPYING,
        /** Every chunk is handed over. */
        DONE,
        /** There was no event since the last snapshot, so there is nothing to write. */
        UNCHANGED,
        /** The shard gave up, because a publish changed which counters it keeps. */
        ABORTED
    }

    static final int CHUNK_BYTES = 1 << 16;

    /** Chunks that are used again, so that most snapshots make no garbage. */
    static final class Pool {
        private final MessageQueue<ByteBuffer> free = QueueType.DEFAULT.create(256);

        private ByteBuffer take() {
            ByteBuffer chunk = free.poll();
            return chunk != null ? chunk : ByteBuffer.allocate(CHUNK_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        }

        void giveBack(ByteBuffer chunk) {
            free.offer(chunk.clear()); // if there are enough already, this one is garbage
        }
    }

    private final long bootId;
    private final int shardCount;
    private final int shardId;
    private final long unlessShardSeq;
    private final Pool pool;
    private final Queue<ByteBuffer> full = new ConcurrentLinkedQueue<>();
    private ByteBuffer chunk;
    private SnapshotHeader header;
    private long heldNanos;
    private long heldInStep;
    private long longestHoldNanos;
    private volatile State state = State.WAITING;
    private volatile boolean cancelled;

    /** @param unlessShardSeq do nothing if this is still the shard's last event */
    SnapshotOutput(long bootId, int shardCount, int shardId, long unlessShardSeq, Pool pool) {
        this.bootId = bootId;
        this.shardCount = shardCount;
        this.shardId = shardId;
        this.unlessShardSeq = unlessShardSeq;
        this.pool = pool;
    }

    // ---- the shard's side ----

    /** @return {@code false} if no snapshot is wanted */
    public boolean begin(
            long shardSeq,
            long newestEventMicros,
            long layoutVersion,
            CounterLayout layout,
            List<Integer> keys,
            List<Long> feedOffsets) {
        if (shardSeq == unlessShardSeq) {
            state = State.UNCHANGED;
            return false;
        }
        header = new SnapshotHeader(
                bootId, shardCount, shardId, shardSeq, newestEventMicros, layoutVersion, layout, keys, feedOffsets);
        chunk = pool.take();
        state = State.COPYING;
        return true;
    }

    /** Where to put the next {@code bytes} bytes. */
    public ByteBuffer room(int bytes) {
        if (chunk.remaining() < bytes) {
            full.add(chunk.flip());
            chunk = pool.take();
        }
        return chunk;
    }

    /** Some copying took this long. */
    public void held(long nanos) {
        heldInStep += nanos;
    }

    /** The shard may take its next message now. */
    public void stepDone() {
        heldNanos += heldInStep;
        longestHoldNanos = Math.max(longestHoldNanos, heldInStep);
        heldInStep = 0;
    }

    /** Everything is copied. */
    public void finish() {
        stepDone();
        full.add(chunk.flip());
        state = State.DONE;
    }

    public void abort() {
        state = State.ABORTED;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    // ---- the writer's side ----

    public State state() {
        return state;
    }

    /** The next full chunk, or {@code null} if there is none now. */
    ByteBuffer poll() {
        return full.poll();
    }

    void giveBack(ByteBuffer written) {
        pool.giveBack(written);
    }

    /** Nobody wants the rest. */
    void cancel() {
        cancelled = true;
    }

    /** Once it is copying. */
    SnapshotHeader header() {
        return header;
    }

    /** How long the shard was busy with it in total. Once it is done. */
    long heldNanos() {
        return heldNanos;
    }

    /** The longest that a message had to wait because of it. Once it is done. */
    long longestHoldNanos() {
        return longestHoldNanos;
    }
}
