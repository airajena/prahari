package io.github.airajena.prahari.core.journal;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * The few file operations the journal writer needs, so tests can replace the disk with one that is
 * full, slow or loses power.
 */
interface JournalFile extends Closeable {

    /** Appends all remaining bytes. */
    void write(ByteBuffer bytes) throws IOException;

    /** Returns once everything written so far would survive a power cut. */
    void force() throws IOException;

    /** Cuts the file back to this size. */
    void truncate(long size) throws IOException;

    /** Creates new, empty files. */
    @FunctionalInterface
    interface Factory {
        JournalFile create(Path path) throws IOException;

        /** How full the disk is. Old files go early when it is nearly full. */
        default JournalRetention.Disk space(Path dir) throws IOException {
            return JournalRetention.Disk.of(dir);
        }
    }

    /** A real file on disk. */
    static JournalFile onDisk(Path path) throws IOException {
        FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        syncDirectory(path.toAbsolutePath().getParent());
        return new JournalFile() {
            @Override
            public void write(ByteBuffer bytes) throws IOException {
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
            }

            @Override
            public void force() throws IOException {
                channel.force(false);
            }

            @Override
            public void truncate(long size) throws IOException {
                channel.truncate(size);
            }

            @Override
            public void close() throws IOException {
                channel.close();
            }
        };
    }

    /** On Linux a new file's name is only durable once its directory is synced. Windows has no such call. */
    private static void syncDirectory(Path dir) {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            // not supported on this system
        }
    }
}
