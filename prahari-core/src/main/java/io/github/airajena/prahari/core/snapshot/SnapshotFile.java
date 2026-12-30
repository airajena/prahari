package io.github.airajena.prahari.core.snapshot;

import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.Window;
import io.github.airajena.prahari.core.shard.CounterLayout;
import io.github.airajena.prahari.core.shard.Shard;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32C;

/**
 * A snapshot of one shard on disk (06 §6.2): {@code shard-03/snap-<bootId>-<shardSeq>.snap}.
 *
 * <p>A file under its final name is complete, because it gets that name only once it is synced. Its checksums
 * are checked before anything in it is used. So a snapshot can make recovery faster, but never wrong.
 */
public final class SnapshotFile implements AutoCloseable {

    /** Older snapshots of a shard are deleted. The second newest is for when the newest is damaged. */
    static final int KEEP = 2;

    /** Also raise this when the order of an enum in {@link #putHeader} changes. */
    private static final short FORMAT_VERSION = 2; // 1 had no places in the outcome feed

    private static final int MAGIC = 0x53485250; // "PRHS" in little-endian order
    private static final int END = 0x21444E45; // "END!"
    private static final int FOOTER_BYTES = 8;
    private static final int MAX_HEADER_BYTES = 4_096;
    private static final Pattern DIRECTORY = Pattern.compile("shard-(\\d{2,5})");
    private static final Pattern NAME = Pattern.compile("snap-(\\d{1,18})-(\\d{1,18})\\.snap");
    private static final long POLL_NANOS = 1_000_000;

    private final Arena arena;
    private final SnapshotHeader header;
    private final MemorySegment body;

    private SnapshotFile(Arena arena, SnapshotHeader header, MemorySegment body) {
        this.arena = arena;
        this.header = header;
        this.body = body;
    }

    /** A finished file. */
    record Written(SnapshotHeader header, long bytes) {}

    // ---- names ----

    private static Path directory(Path snapshots, int shardId) {
        return snapshots.resolve("shard-%02d".formatted(shardId));
    }

    private static Path path(Path snapshots, SnapshotHeader header) {
        return directory(snapshots, header.shardId())
                .resolve("snap-%016d-%015d.snap".formatted(header.bootId(), header.shardSeq()));
    }

    /** The shards that have a directory. */
    public static List<Integer> shards(Path snapshots) throws IOException {
        return names(snapshots).stream()
                .map(DIRECTORY::matcher)
                .filter(Matcher::matches)
                .map(m -> Integer.parseInt(m.group(1)))
                .sorted()
                .toList();
    }

    /** All snapshots of a shard, the newest first. */
    public static List<Path> list(Path snapshots, int shardId) throws IOException {
        record Named(Path file, long bootId, long shardSeq) {}
        Path directory = directory(snapshots, shardId);
        return names(directory).stream()
                .map(NAME::matcher)
                .filter(Matcher::matches)
                .map(m ->
                        new Named(directory.resolve(m.group()), Long.parseLong(m.group(1)), Long.parseLong(m.group(2))))
                .sorted(Comparator.comparingLong(Named::bootId)
                        .thenComparingLong(Named::shardSeq)
                        .reversed())
                .map(Named::file)
                .toList();
    }

    private static List<String> names(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(f -> f.getFileName().toString()).toList();
        } catch (NoSuchFileException e) {
            return List.of();
        }
    }

    // ---- writing ----

    /**
     * Writes a snapshot while the shard is copying it, and deletes the shard's older ones.
     *
     * @param shardStopped whether the shard will never finish it
     * @return {@code null} if the shard gave up or had nothing new
     */
    static Written write(Path snapshots, SnapshotOutput out, BooleanSupplier shardStopped) throws IOException {
        Path unfinished = null;
        try {
            while (out.state() == SnapshotOutput.State.WAITING) {
                if (shardStopped.getAsBoolean()) {
                    return null;
                }
                LockSupport.parkNanos(POLL_NANOS);
            }
            if (out.state() == SnapshotOutput.State.UNCHANGED) {
                return null;
            }
            Path file = path(snapshots, out.header());
            Files.createDirectories(file.getParent());
            unfinished = file.resolveSibling(file.getFileName() + ".tmp");
            long bytes;
            try (FileChannel channel = FileChannel.open(
                    unfinished,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE)) {
                if (!writeTo(channel, out, shardStopped)) {
                    return null;
                }
                channel.force(true);
                bytes = channel.size();
            }
            Files.move(unfinished, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            unfinished = null;
            syncDirectory(file.getParent());
            for (Path old :
                    list(snapshots, out.header().shardId()).stream().skip(KEEP).toList()) {
                Files.deleteIfExists(old);
            }
            return new Written(out.header(), bytes);
        } finally {
            out.cancel();
            if (unfinished != null) {
                Files.deleteIfExists(unfinished);
            }
        }
    }

    private static boolean writeTo(FileChannel channel, SnapshotOutput out, BooleanSupplier shardStopped)
            throws IOException {
        ByteBuffer head = ByteBuffer.allocate(MAX_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        putHeader(out.header(), head);
        writeAll(channel, head.flip());
        CRC32C crc = new CRC32C();
        while (true) {
            boolean stopped = shardStopped.getAsBoolean();
            SnapshotOutput.State state = out.state(); // before looking for a chunk, or the last could be missed
            ByteBuffer chunk = out.poll();
            if (chunk != null) {
                crc.update(chunk.duplicate());
                writeAll(channel, chunk);
                out.giveBack(chunk);
            } else if (state == SnapshotOutput.State.DONE) {
                break;
            } else if (state == SnapshotOutput.State.ABORTED || stopped) {
                return false;
            } else {
                LockSupport.parkNanos(POLL_NANOS);
            }
        }
        ByteBuffer footer = ByteBuffer.allocate(FOOTER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        writeAll(channel, footer.putInt((int) crc.getValue()).putInt(END).flip());
        return true;
    }

    private static void writeAll(FileChannel channel, ByteBuffer bytes) throws IOException {
        while (bytes.hasRemaining()) {
            channel.write(bytes);
        }
    }

    /** Makes the new name survive a power loss. Windows does not offer that; there the name may get lost. */
    private static void syncDirectory(Path directory) {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            // Losing the newest snapshot only makes recovery slower.
        }
    }

    /** Deletes what a crash in the middle of writing left behind. */
    static void deleteUnfinished(Path snapshots) throws IOException {
        for (int shardId : shards(snapshots)) {
            Path directory = directory(snapshots, shardId);
            for (String name : names(directory)) {
                if (name.endsWith(".snap.tmp")) {
                    Files.deleteIfExists(directory.resolve(name));
                }
            }
        }
    }

    private static void putHeader(SnapshotHeader h, ByteBuffer out) {
        out.putInt(MAGIC);
        out.putShort(FORMAT_VERSION);
        out.putShort((short) 0); // the length of the header, filled in below
        out.putShort((short) h.shardId());
        out.putShort((short) h.shardCount());
        out.putLong(h.bootId());
        out.putLong(h.shardSeq());
        out.putLong(h.newestEventMicros());
        out.putLong(h.layoutVersion());
        h.keys().forEach(out::putInt);
        out.putShort((short) h.layout().specs().size());
        for (CounterSpec spec : h.layout().specs()) {
            out.put(spec.entity().code());
            out.put((byte) spec.kind().ordinal());
            out.put((byte) spec.window().ordinal());
            out.put(spec.event().code());
        }
        out.putShort((short) h.feedOffsets().size());
        h.feedOffsets().forEach(out::putLong);
        out.putShort(6, (short) (out.position() + Integer.BYTES));
        CRC32C crc = new CRC32C();
        crc.update(out.duplicate().flip());
        out.putInt((int) crc.getValue());
    }

    // ---- reading ----

    /**
     * Opens a snapshot and checks all of it.
     *
     * @throws IOException if it cannot be used; the message says why
     */
    public static SnapshotFile open(Path file) throws IOException {
        Arena arena = Arena.ofShared();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            MemorySegment all = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size(), arena);
            return check(arena, all);
        } catch (IOException | RuntimeException e) {
            arena.close();
            throw e instanceof IOException io ? io : new IOException("not readable: " + e, e);
        }
    }

    private static SnapshotFile check(Arena arena, MemorySegment all) throws IOException {
        SnapshotInput in = new SnapshotInput(all);
        require(in.getInt() == MAGIC, "not a snapshot");
        int version = in.getShort();
        require(version == FORMAT_VERSION, "format version " + version + " is not " + FORMAT_VERSION);
        int headerBytes = in.getShort();
        long bodyBytes = all.byteSize() - headerBytes - FOOTER_BYTES;
        require(bodyBytes > 0, "incomplete");
        SnapshotInput headerCrc = new SnapshotInput(all.asSlice(headerBytes - Integer.BYTES, Integer.BYTES));
        require(headerCrc.getInt() == checksum(all.asSlice(0, headerBytes - Integer.BYTES)), "damaged header");
        MemorySegment body = all.asSlice(headerBytes, bodyBytes);
        SnapshotInput footer = new SnapshotInput(all.asSlice(headerBytes + bodyBytes, FOOTER_BYTES));
        require(footer.getInt() == checksum(body) && footer.getInt() == END, "damaged");
        return new SnapshotFile(arena, getHeader(in), body);
    }

    private static void require(boolean ok, String otherwise) throws IOException {
        if (!ok) {
            throw new IOException(otherwise);
        }
    }

    private static int checksum(MemorySegment bytes) {
        CRC32C crc = new CRC32C();
        for (long at = 0; at < bytes.byteSize(); at += 1 << 30) { // a buffer can not hold more than 2 GB
            crc.update(
                    bytes.asSlice(at, Math.min(1 << 30, bytes.byteSize() - at)).asByteBuffer());
        }
        return (int) crc.getValue();
    }

    private static SnapshotHeader getHeader(SnapshotInput in) {
        int shardId = in.getShort();
        int shardCount = in.getShort();
        long bootId = in.getLong();
        long shardSeq = in.getLong();
        long newestEventMicros = in.getLong();
        long layoutVersion = in.getLong();
        List<Integer> keys = new ArrayList<>();
        for (int i = 0; i < EntityType.values().length; i++) {
            keys.add(in.getInt());
        }
        List<CounterSpec> specs = new ArrayList<>();
        for (int left = in.getShort(); left > 0; left--) {
            specs.add(new CounterSpec(
                    EntityType.ofCode(in.getByte()),
                    CounterKind.values()[in.getByte()],
                    Window.values()[in.getByte()],
                    EventType.ofCode(in.getByte())));
        }
        List<Long> feedOffsets = new ArrayList<>();
        for (int left = in.getShort(); left > 0; left--) {
            feedOffsets.add(in.getLong());
        }
        return new SnapshotHeader(
                bootId,
                shardCount,
                shardId,
                shardSeq,
                newestEventMicros,
                layoutVersion,
                new CounterLayout(specs),
                keys,
                feedOffsets);
    }

    public SnapshotHeader header() {
        return header;
    }

    /** Gives a shard that has not started these counters. */
    public void loadInto(Shard shard) {
        shard.restore(header, new SnapshotInput(body));
    }

    @Override
    public void close() {
        arena.close();
    }
}
