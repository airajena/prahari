package io.github.airajena.prahari.core.journal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Real files on a disk that can be full, refuse to sync, or lose power. */
final class FakeDisk implements JournalFile.Factory {
    volatile boolean full;
    volatile boolean syncFails;
    private boolean powerOff;
    private final Map<Path, Long> synced = new HashMap<>();
    private final List<JournalFile> open = new ArrayList<>();

    /** Always roomy, so that no test depends on how full the disk of this computer is. */
    @Override
    public JournalRetention.Disk space(Path dir) {
        return new JournalRetention.Disk(1L << 40, 1L << 40);
    }

    @Override
    public synchronized JournalFile create(Path path) throws IOException {
        checkPower();
        if (full) {
            throw new IOException("disk full");
        }
        JournalFile real = JournalFile.onDisk(path);
        synced.put(path, 0L);
        open.add(real);
        return new JournalFile() {
            @Override
            public void write(ByteBuffer bytes) throws IOException {
                synchronized (FakeDisk.this) {
                    checkPower();
                    if (full) {
                        real.write(bytes.limit(bytes.position() + bytes.remaining() / 2)); // half of it fits
                        throw new IOException("disk full");
                    }
                    real.write(bytes);
                }
            }

            @Override
            public void force() throws IOException {
                synchronized (FakeDisk.this) {
                    checkPower();
                    if (syncFails) {
                        throw new IOException("sync failed");
                    }
                    synced.put(path, Files.size(path));
                }
            }

            @Override
            public void truncate(long size) throws IOException {
                synchronized (FakeDisk.this) {
                    checkPower();
                    real.truncate(size);
                }
            }

            @Override
            public void close() throws IOException {
                real.close();
            }
        };
    }

    private void checkPower() throws IOException {
        if (powerOff) {
            throw new IOException("power is off");
        }
    }

    /** Throws away everything that was not synced. Nothing can be written after this. */
    synchronized void cutPower() throws IOException {
        powerOff = true;
        for (JournalFile file : open) {
            file.close();
        }
        for (Map.Entry<Path, Long> file : synced.entrySet()) {
            if (Files.exists(file.getKey())) {
                try (FileChannel channel = FileChannel.open(file.getKey(), StandardOpenOption.WRITE)) {
                    channel.truncate(file.getValue());
                }
            }
        }
    }
}
