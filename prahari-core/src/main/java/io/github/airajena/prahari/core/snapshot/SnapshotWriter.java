package io.github.airajena.prahari.core.snapshot;

import io.github.airajena.prahari.core.shard.Shard;
import io.github.airajena.prahari.core.shard.ShardGroup;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.locks.LockSupport;

/**
 * Takes a snapshot of every shard once in a while, one shard after the other, so that a restart needs to
 * replay only the journal since then (design doc §13).
 *
 * <p>The shards only copy their counters. This thread does everything that touches the disk. If a snapshot
 * fails, the older ones are still there, and at worst the next recovery replays the whole day.
 */
public final class SnapshotWriter implements AutoCloseable {

    /** How often a snapshot is started again after a publish got in the way. */
    private static final int TRIES = 3;

    private final ShardGroup shards;
    private final Path dir;
    private final long intervalNanos;
    private final long bootId;
    private final SnapshotListener listener;
    private final long[] lastSeq;
    private final SnapshotOutput.Pool pool = new SnapshotOutput.Pool();
    private volatile boolean closed;
    private Thread thread;

    /**
     * Create this before the shards start.
     *
     * @param interval the time between two rounds
     * @param bootId the same number as in the journal's files
     */
    public SnapshotWriter(ShardGroup shards, Path dir, Duration interval, long bootId, SnapshotListener listener) {
        this.shards = Objects.requireNonNull(shards, "shards");
        this.dir = Objects.requireNonNull(dir, "dir");
        this.intervalNanos = interval.toNanos();
        this.bootId = bootId;
        this.listener = Objects.requireNonNull(listener, "listener");
        this.lastSeq = new long[shards.size()];
        for (int i = 0; i < lastSeq.length; i++) {
            lastSeq[i] = shards.shard(i).shardSeq();
        }
    }

    /** Takes the first round after one interval. */
    public synchronized void start() {
        if (thread != null) {
            throw new IllegalStateException("snapshot writer already started");
        }
        thread = Thread.ofPlatform().name("prahari-snapshots").daemon(true).start(this::loop);
    }

    private void loop() {
        try {
            SnapshotFile.deleteUnfinished(dir);
        } catch (IOException e) {
            listener.failed(-1, e); // they only take space
        }
        long next = System.nanoTime() + intervalNanos;
        while (!closed) {
            long left = next - System.nanoTime();
            if (left > 0) {
                LockSupport.parkNanos(this, left);
                continue;
            }
            takeAll();
            next = System.nanoTime() + intervalNanos;
        }
    }

    /** Takes one round now. For a caller that did not {@link #start} this. Somebody must keep the shards going. */
    public void takeAll() {
        for (int i = 0; i < shards.size() && !closed; i++) {
            try {
                take(shards.shard(i));
            } catch (IOException | RuntimeException e) {
                listener.failed(i, e);
            }
        }
    }

    private void take(Shard shard) throws IOException {
        for (int i = 0; i < TRIES; i++) {
            long from = System.nanoTime();
            SnapshotOutput out = ask(shard);
            SnapshotFile.Written written = SnapshotFile.write(dir, out, () -> closed || shard.isStopped());
            if (written != null) {
                done(out, written, System.nanoTime() - from);
                return;
            }
            if (out.state() != SnapshotOutput.State.ABORTED) {
                return;
            }
        }
    }

    private SnapshotOutput ask(Shard shard) {
        SnapshotOutput out = new SnapshotOutput(bootId, shards.size(), shard.id(), lastSeq[shard.id()], pool);
        shard.snapshot(out);
        return out;
    }

    private void done(SnapshotOutput out, SnapshotFile.Written written, long tookNanos) {
        lastSeq[written.header().shardId()] = written.header().shardSeq();
        listener.taken(written.header(), written.bytes(), out.heldNanos(), out.longestHoldNanos(), tookNanos);
    }

    /** Stops at once, in the middle of a snapshot if need be. Close this before the shards. */
    @Override
    public synchronized void close() {
        closed = true;
        if (thread != null) {
            LockSupport.unpark(thread);
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
