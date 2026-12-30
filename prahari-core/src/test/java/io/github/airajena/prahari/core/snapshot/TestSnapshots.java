package io.github.airajena.prahari.core.snapshot;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.file.Path;

/** Lets tests outside this package take snapshots without a thread. */
public final class TestSnapshots {

    private TestSnapshots() {}

    public static SnapshotOutput output(long bootId, int shardCount, int shardId) {
        return new SnapshotOutput(bootId, shardCount, shardId, -1, new SnapshotOutput.Pool());
    }

    /** Everything that was handed over so far. */
    public static SnapshotInput input(SnapshotOutput out) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (ByteBuffer chunk = out.poll(); chunk != null; chunk = out.poll()) {
            all.write(chunk.array(), 0, chunk.limit());
        }
        return new SnapshotInput(MemorySegment.ofArray(all.toByteArray()));
    }

    public static SnapshotHeader header(SnapshotOutput out) {
        return out.header();
    }

    /** Writes a snapshot that the shard has finished. Returns {@code false} if the shard gave up. */
    public static boolean write(Path dir, SnapshotOutput out) throws IOException {
        return SnapshotFile.write(dir, out, () -> true) != null;
    }

    public static long longestHoldNanos(SnapshotOutput out) {
        return out.longestHoldNanos();
    }
}
