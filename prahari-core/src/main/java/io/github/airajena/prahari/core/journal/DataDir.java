package io.github.airajena.prahari.core.journal;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Prahari's data directory, locked so that only one process uses it (FM-JRN-7). The operating system
 * drops the lock when the process ends, however it ends.
 */
public final class DataDir implements AutoCloseable {

    private final Path path;
    private final FileChannel lockFile;

    private DataDir(Path path, FileChannel lockFile) {
        this.path = path;
        this.lockFile = lockFile;
    }

    /** @throws IOException if another process is using the directory */
    public static DataDir open(Path path) throws IOException {
        Files.createDirectories(path);
        FileChannel channel =
                FileChannel.open(path.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = channel.tryLock();
        } catch (OverlappingFileLockException e) {
            lock = null;
        }
        if (lock == null) {
            channel.close();
            throw new IOException("data directory " + path.toAbsolutePath() + " is in use by another Prahari process");
        }
        return new DataDir(path, channel);
    }

    public Path journal() {
        return path.resolve("journal");
    }

    public Path snapshots() {
        return path.resolve("snapshots");
    }

    @Override
    public void close() throws IOException {
        lockFile.close();
    }
}
