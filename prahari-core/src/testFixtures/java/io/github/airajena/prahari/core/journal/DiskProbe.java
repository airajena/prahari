package io.github.airajena.prahari.core.journal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.locks.LockSupport;

/**
 * Flushes a small file again and again, to know how slow the disk is right now. What a crash loses is as old as one
 * flush, and the shared disk of a CI machine sometimes takes more than a second for one. A crash test that measures the
 * disk can tell that from a journal that waits too long.
 */
public final class DiskProbe {

    private static final long PAUSE_NANOS = 20_000_000;

    private final Thread thread;
    private volatile boolean stopped;
    private volatile IOException failure;
    private long slowestNanos;

    /** @param file a new file on the same disk as the journal, but not in its folder */
    public DiskProbe(Path file) {
        thread = Thread.ofPlatform().daemon(true).name("disk-probe").start(() -> flush(file));
    }

    private void flush(Path file) {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            while (!stopped) {
                long start = System.nanoTime();
                channel.write(ByteBuffer.allocate(512), 0);
                channel.force(true);
                slowestNanos = Math.max(slowestNanos, System.nanoTime() - start);
                LockSupport.parkNanos(PAUSE_NANOS);
            }
        } catch (IOException e) {
            failure = e;
        }
    }

    /** Waits for the flush that is under way, because that is the one that matters after a kill. */
    public long stopAndGetSlowestNanos() throws IOException, InterruptedException {
        stopped = true;
        thread.join();
        if (failure != null) {
            throw failure;
        }
        return slowestNanos;
    }
}
