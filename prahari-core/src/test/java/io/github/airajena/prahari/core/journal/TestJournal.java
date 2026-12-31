package io.github.airajena.prahari.core.journal;

import io.github.airajena.prahari.core.decision.JournalQueue;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** One boot's journal writer on a {@link FakeDisk}, for tests outside this package. */
public final class TestJournal {

    private final Path dir;
    private final FakeDisk disk = new FakeDisk();
    private final AtomicLong durable = new AtomicLong();
    private final JournalWriter writer;

    public TestJournal(JournalQueue queue, Path dir, int shardCount, long bootId, LongSupplier nanoTime)
            throws IOException {
        this.dir = dir;
        JournalListener listener = new JournalListener() {
            @Override
            public void committed(int records, long bytes, long syncNanos, long oldestWaitNanos) {
                durable.addAndGet(records);
            }
        };
        this.writer = new JournalWriter(queue, JournalConfig.in(dir), shardCount, bootId, listener, disk, nanoTime);
    }

    public void start(long nowMicros) {
        writer.start(nowMicros);
    }

    /** One step of a writer that was not started. */
    public boolean step() {
        return writer.step();
    }

    /** Records that a power cut now would not lose. */
    public long durable() {
        return durable.get();
    }

    /** See {@link JournalWriter#outcomesOnDisk()}. */
    public Map<Integer, Long> outcomesOnDisk() {
        return writer.outcomesOnDisk();
    }

    public void diskFull(boolean full) {
        disk.full = full;
    }

    public void syncFails(boolean fails) {
        disk.syncFails = fails;
    }

    public void cutPower() throws IOException {
        disk.cutPower();
    }

    public void close() throws IOException {
        writer.close();
    }

    /** Cuts the newest file at a random byte, as a damaged disk might. */
    public static void truncateNewestFile(Path dir, Random random) throws IOException {
        List<SegmentName> names = SegmentName.list(dir);
        if (!names.isEmpty()) {
            Path file = names.getLast().in(dir);
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
                channel.truncate((long) (random.nextDouble() * Files.size(file)));
            }
        }
    }

    public Path dir() {
        return dir;
    }
}
