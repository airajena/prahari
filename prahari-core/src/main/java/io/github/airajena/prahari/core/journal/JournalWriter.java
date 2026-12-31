package io.github.airajena.prahari.core.journal;

import io.github.airajena.prahari.core.decision.BackfillRecord;
import io.github.airajena.prahari.core.decision.DecisionRecord;
import io.github.airajena.prahari.core.decision.JournalQueue;
import io.github.airajena.prahari.core.decision.JournalRecord;
import io.github.airajena.prahari.core.decision.OutcomeRecord;
import io.github.airajena.prahari.core.decision.PayeeMergeRecord;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;

/**
 * The single thread that writes finished decisions to disk (design doc §9).
 *
 * <p><b>Group commit.</b> Records are collected in a buffer and synced together: 5 ms after the oldest
 * one was handed over, or as soon as 256 are waiting. One fsync then pays for many records. Callers
 * already have their answer, so a crash can lose the records of the last few milliseconds (NFR-5).
 *
 * <p><b>Failures.</b> The buffer is only emptied after a successful sync. If a write or sync fails, the
 * writer cuts the file back to its last synced byte, waits a second, and writes the whole batch again
 * to a new file. While it is stuck its queue fills up, and new requests get the overload fallback
 * before they touch a counter. So a record is never dropped (FM-JRN-1).
 *
 * <p>Tests can skip the thread and call {@link #step} themselves.
 */
public final class JournalWriter implements AutoCloseable {

    private static final long NOTHING_WAITS = Long.MIN_VALUE;
    private static final int BUFFER_BYTES = 1 << 20;
    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long MAX_PARK_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    private final JournalQueue queue;
    private final JournalConfig config;
    private final int shardCount;
    private final long bootId;
    private final JournalListener listener;
    private final JournalFile.Factory files;
    private final LongSupplier nanoTime;

    /** Everything after the last successful sync: {@code [0, written)} is in the file already. */
    private final ByteBuffer buffer = ByteBuffer.allocateDirect(BUFFER_BYTES).order(ByteOrder.LITTLE_ENDIAN);

    private int written;
    private int unsynced;
    private long oldestHandedOff;

    private JournalFile file;
    private SegmentName segment;
    private long hourStart = Long.MIN_VALUE;
    private long syncedBytes;

    private JournalRecord next;
    private boolean failed;
    private long retryAt;

    /** When the oldest record that is not on disk yet was handed over, or {@link #NOTHING_WAITS}. */
    private volatile long waitingSince = NOTHING_WAITS;

    /** Since the last sync, per partition of the outcome feed. */
    private final Map<Integer, Long> outcomesWritten = new HashMap<>();

    private volatile Map<Integer, Long> outcomesOnDisk = Map.of();

    private long historiesWritten;
    private volatile long historiesOnDisk;

    private volatile long heldFromMicros = Long.MAX_VALUE;

    private volatile boolean running;
    private volatile Throwable failure;
    private Thread thread;

    /**
     * @param shardCount written to file headers, because replay needs it
     * @param bootId a number unique to this run of the process, such as the receive time at startup
     */
    public JournalWriter(
            JournalQueue queue, JournalConfig config, int shardCount, long bootId, JournalListener listener)
            throws IOException {
        this(queue, config, shardCount, bootId, listener, JournalFile::onDisk, System::nanoTime);
    }

    JournalWriter(
            JournalQueue queue,
            JournalConfig config,
            int shardCount,
            long bootId,
            JournalListener listener,
            JournalFile.Factory files,
            LongSupplier nanoTime)
            throws IOException {
        this.queue = Objects.requireNonNull(queue, "queue");
        this.config = Objects.requireNonNull(config, "config");
        this.shardCount = shardCount;
        this.bootId = bootId;
        this.listener = Objects.requireNonNull(listener, "listener");
        this.files = files;
        this.nanoTime = nanoTime;
        Files.createDirectories(config.dir());
    }

    /**
     * Keeps every segment with records from this moment on, however old, until the next call.
     * {@code Long.MAX_VALUE} keeps none. For a reader that works on old segments, such as a back-test.
     */
    public void holdFrom(long micros) {
        heldFromMicros = micros;
    }

    /**
     * Creates the first file and starts the thread. Creating a file takes several syncs. If the first record had
     * to wait for them, a crash right after the start would lose far more than the last few milliseconds.
     *
     * @param nowMicros the receive time that a request would get now
     */
    public synchronized void start(long nowMicros) {
        if (thread != null) {
            throw new IllegalStateException("journal writer already started");
        }
        open(SegmentName.hourOf(nowMicros), nowMicros); // if this fails, the thread tries again
        running = true;
        thread = Thread.ofPlatform().name("prahari-journal").daemon(true).start(this::loop);
    }

    private void loop() {
        try {
            while (running) {
                if (!step()) {
                    pause();
                }
            }
        } catch (Throwable t) {
            failure = t; // the queue now fills up, and requests get the overload fallback
        }
    }

    private void pause() {
        if (failed) {
            LockSupport.parkNanos(Math.min(retryAt - nanoTime.getAsLong(), MAX_PARK_NANOS));
        } else if (unsynced > 0) {
            // Sleep until the batch is due. Records arriving meanwhile join it; waking for each of them
            // would only slow down the requests that send them.
            LockSupport.parkNanos(oldestHandedOff + config.commitInterval().toNanos() - nanoTime.getAsLong());
        } else {
            queue.awaitRecord(MAX_PARK_NANOS);
        }
    }

    /**
     * Does one piece of work: takes one record, or, if there is none, hands the buffer to the operating
     * system and syncs it if it is due.
     *
     * @return {@code false} if there is nothing to do right now
     */
    boolean step() {
        if (failed) {
            if (nanoTime.getAsLong() - retryAt < 0 || !retry()) {
                return false;
            }
        }
        if (next == null) {
            next = queue.poll();
        }
        if (next != null) {
            return append();
        }
        if (unsynced == 0) {
            return false;
        }
        if (nanoTime.getAsLong() - oldestHandedOff >= config.commitInterval().toNanos()) {
            return commit();
        }
        // A killed process loses its own memory, but not what the operating system already has.
        write();
        return false;
    }

    /** Puts {@link #next} in the buffer. On failure it stays in {@code next} for the retry. */
    private boolean append() {
        long hour = SegmentName.hourOf(next.receiveMicros());
        if (file != null && hour > hourStart) {
            if (!commit()) {
                return false;
            }
            closeFile();
        }
        // A record that comes late, just after the hour, goes into the newer file.
        if (file == null && !open(Math.max(hour, hourStart), next.receiveMicros())) {
            return false;
        }
        if (unsynced == 0 || next.handedOffNanos() - oldestHandedOff < 0) {
            oldestHandedOff = next.handedOffNanos();
            waitingSince = oldestHandedOff;
        }
        RecordCodec.encode(
                switch (next) {
                    case DecisionRecord decision -> JournaledDecision.of(decision);
                    case OutcomeRecord outcome -> JournaledOutcome.of(outcome);
                    case PayeeMergeRecord merge -> JournaledMerge.of(merge);
                    case BackfillRecord backfill -> JournaledBackfill.of(backfill);
                },
                buffer);
        if (next instanceof OutcomeRecord outcome) {
            outcomesWritten.put(outcome.outcome().partition(), outcome.outcome().offset());
        }
        if (next instanceof BackfillRecord) {
            historiesWritten++;
        }
        next = null;
        unsynced++;
        if (unsynced >= config.commitRecords() || buffer.remaining() < RecordCodec.MAX_RECORD_BYTES) {
            return commit();
        }
        return true;
    }

    private boolean open(long hour, long createdMicros) {
        try {
            JournalRetention.sweep(
                    config.dir(), hour, config.retention(), heldFromMicros, files.space(config.dir()), listener);
        } catch (IOException e) {
            listener.writeFailed(e); // keeping old files does no harm
        }
        try {
            segment = SegmentName.next(config.dir(), hour);
            file = files.create(segment.in(config.dir()));
            hourStart = hour;
            syncedBytes = 0;
            ByteBuffer header = ByteBuffer.allocate(SegmentHeader.BYTES).order(ByteOrder.LITTLE_ENDIAN);
            new SegmentHeader(hour, createdMicros, bootId, shardCount).encode(header);
            file.write(header.flip());
            file.force();
            syncedBytes = SegmentHeader.BYTES;
            return true;
        } catch (IOException e) {
            return fail(e);
        }
    }

    private boolean write() {
        try {
            if (written < buffer.position()) {
                ByteBuffer rest = buffer.duplicate().flip().position(written);
                file.write(rest);
                written = buffer.position();
            }
            return true;
        } catch (IOException e) {
            return fail(e);
        }
    }

    private boolean commit() {
        if (unsynced == 0) {
            return true;
        }
        if (!write()) {
            return false;
        }
        long from = nanoTime.getAsLong();
        try {
            file.force();
        } catch (IOException e) {
            return fail(e);
        }
        long now = nanoTime.getAsLong();
        int records = unsynced;
        int bytes = buffer.position();
        syncedBytes += bytes;
        buffer.clear();
        written = 0;
        unsynced = 0;
        waitingSince = NOTHING_WAITS;
        if (!outcomesWritten.isEmpty()) {
            Map<Integer, Long> all = new HashMap<>(outcomesOnDisk);
            all.putAll(outcomesWritten);
            outcomesOnDisk = Map.copyOf(all);
            outcomesWritten.clear();
        }
        historiesOnDisk = historiesWritten;
        listener.committed(records, bytes, now - from, now - oldestHandedOff);
        return true;
    }

    /**
     * Gives up on the current file. After a failed sync nobody knows which of its unsynced bytes reached
     * the disk, so they are cut off and everything since the last good sync is written again elsewhere.
     */
    private boolean fail(IOException error) {
        failed = true;
        retryAt = nanoTime.getAsLong() + RETRY_NANOS;
        written = 0;
        if (file != null) {
            try {
                file.truncate(syncedBytes);
            } catch (IOException e) {
                error.addSuppressed(e); // the reader will report the leftovers as damage, but lose nothing
            }
            closeFile();
            if (syncedBytes == 0) {
                try {
                    Files.deleteIfExists(segment.in(config.dir()));
                } catch (IOException e) {
                    error.addSuppressed(e);
                }
            }
        }
        listener.writeFailed(error);
        return false;
    }

    private boolean retry() {
        failed = false;
        return unsynced == 0 || (open(hourStart, next == null ? hourStart : next.receiveMicros()) && commit());
    }

    private void closeFile() {
        try {
            file.close();
        } catch (IOException e) {
            listener.writeFailed(e); // everything that matters is already synced
        }
        file = null;
    }

    /** How long the oldest record that is not on disk yet has waited, or 0. Any thread may ask. */
    public long lagNanos() {
        long since = waitingSince;
        return since == NOTHING_WAITS ? 0 : Math.max(0, nanoTime.getAsLong() - since);
    }

    /**
     * The newest outcome of this run that is safely on disk, with all before it, per partition of the outcome
     * feed. Any thread may ask.
     */
    public Map<Integer, Long> outcomesOnDisk() {
        return outcomesOnDisk;
    }

    /** How many records of backfills of this run are safely on disk. Any thread may ask. */
    public long historiesOnDisk() {
        return historiesOnDisk;
    }

    /** Why the journal thread stopped, or {@code null}. Set only by a bug, never by a disk problem. */
    public Throwable failure() {
        return failure;
    }

    /**
     * Writes and syncs everything that was handed over, then stops. Close the engine first, so that
     * nothing more arrives. If the disk still fails, this tries once more and gives up.
     *
     * @throws IOException if records could not be written
     */
    @Override
    public synchronized void close() throws IOException {
        running = false;
        if (thread != null) {
            queue.stopWaiting();
            LockSupport.unpark(thread);
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while stopping the journal writer", e);
            }
        }
        if (failure != null) {
            throw new IOException("the journal thread had already stopped", failure);
        }
        retryAt = nanoTime.getAsLong();
        do {
            step();
        } while (!failed && (next != null || queue.size() > 0));
        if (failed || !commit()) {
            int lost = unsynced + (next == null ? 0 : 1) + queue.size();
            throw new IOException(lost + " journal records could not be written");
        }
        if (file != null) {
            closeFile();
        }
    }
}
