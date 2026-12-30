package io.github.airajena.prahari.core.journal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Reads a journal from its first record to its last (06 §3.9).
 *
 * <p>A half-written end is normal after a crash, and can only be at the end of a boot's last file.
 * Damage anywhere else is corruption: the reader reports it, skips to the next valid record and goes
 * on, so one bad sector does not cost the rest of the day.
 */
public final class JournalReader {

    public static final long UNKNOWN_BOOT = Long.MIN_VALUE;

    /** Hours of files that {@link #readLastDay} reads before the newest one. */
    private static final int DAY_HOURS = 24;

    /** Receives the journal in order. */
    public interface Visitor {

        /** Reading does not start at the beginning of the journal. Called at most once, first. */
        default void olderFilesSkipped() {}

        /** How many files will be read. Called once, before the first {@link #segment}. */
        default void files(int count) {}

        /**
         * The next file starts. {@code bootId} changes when the process was restarted.
         *
         * @param bootId {@link #UNKNOWN_BOOT} if the file's header is damaged and its neighbours do not
         *     tell; {@code shardCount} is then 0
         */
        default void segment(String file, long bootId, int shardCount) {}

        void decision(JournaledDecision decision);

        /** Something else that changed counters. Whoever rebuilds counters needs these too. */
        default void other(JournaledEvent event) {}

        default void damage(Damage damage) {}
    }

    /**
     * Bytes that are not valid records.
     *
     * @param offset where they start in the file
     * @param bytes how many were skipped
     */
    public record Damage(Kind kind, String file, long offset, long bytes) {

        public enum Kind {
            /** The half-written end a crash leaves behind. Those decisions were never durable. */
            TORN_TAIL,
            /** A damaged file. Decisions that were durable are gone. */
            CORRUPTION
        }
    }

    private static final int WINDOW_BYTES = 1 << 20;

    /** Reading this much too much costs less than searching on. */
    private static final int SEARCH_BYTES = 1 << 16;

    private final Path dir;

    public JournalReader(Path dir) {
        this.dir = Objects.requireNonNull(dir, "dir");
    }

    /**
     * Reads everything.
     *
     * @throws JournalFormatException if a newer build wrote a file
     */
    public void read(Visitor visitor) throws IOException {
        List<SegmentName> names = SegmentName.list(dir);
        read(names, 0, names.size(), Long.MAX_VALUE, visitor);
    }

    /**
     * Reads every record of the 24 hours before the newest one: all that a counter can still contain
     * (FR-44). Whole files are read, so up to an hour more than that comes along.
     *
     * @throws JournalFormatException if a newer build wrote a file
     */
    public void readLastDay(Visitor visitor) throws IOException {
        List<SegmentName> names = SegmentName.list(dir);
        int first = firstOfLastDay(names);
        if (first > 0) {
            visitor.olderFilesSkipped();
        }
        read(names, first, names.size(), Long.MAX_VALUE, visitor);
    }

    private int firstOfLastDay(List<SegmentName> names) throws IOException {
        int newest = names.size() - 1;
        while (newest >= 0 && !hasRecords(names.get(newest))) {
            newest--; // a crash can leave a file behind before its first record
        }
        int first = 0;
        if (newest >= 0) {
            long from = names.get(newest).hourStartMicros() - DAY_HOURS * SegmentName.HOUR_MICROS;
            while (names.get(first).hourStartMicros() < from) {
                first++;
            }
        }
        return first;
    }

    /**
     * Reads every record received from {@code fromMicros} on, and a few before. Does not read the hours before,
     * nor most of what came before in the same hour. Records are only nearly sorted by receive time, so give a
     * moment somewhat before the first one that matters.
     *
     * @return {@code false}, without reading anything, if that includes hours that {@link #readLastDay} leaves out
     * @throws JournalFormatException if a newer build wrote a file
     */
    public boolean readFrom(long fromMicros, Visitor visitor) throws IOException {
        List<SegmentName> names = SegmentName.list(dir);
        int first = firstOfLastDay(names);
        if (names.isEmpty() || first > 0 && fromMicros < names.get(first).hourStartMicros()) {
            return false;
        }
        while (first < names.size() && names.get(first).hourStartMicros() < SegmentName.hourOf(fromMicros)) {
            first++;
        }
        visitor.olderFilesSkipped(); // or the first ones of this file, which is the same to the visitor
        read(names, first, names.size(), fromMicros, Long.MAX_VALUE, visitor);
        return true;
    }

    /**
     * Reads the records received in {@code [fromMicros, untilMicros]}, and some around them, because it
     * starts at a full hour. Records are only nearly sorted by receive time, so read a little further than
     * the last moment that matters.
     *
     * <p>Works while the journal is being written: a half-written last record is a torn tail.
     *
     * @throws java.nio.file.NoSuchFileException if a file is deleted meanwhile
     * @throws JournalFormatException if a newer build wrote a file
     */
    public void readRange(long fromMicros, long untilMicros, Visitor visitor) throws IOException {
        List<SegmentName> names = SegmentName.list(dir);
        int first = 0;
        while (first < names.size() && names.get(first).hourStartMicros() < SegmentName.hourOf(fromMicros)) {
            first++;
        }
        int end = first;
        while (end < names.size() && names.get(end).hourStartMicros() <= untilMicros) {
            end++;
        }
        if (first > 0) {
            visitor.olderFilesSkipped();
        }
        // The file after the last one tells whether a torn end is normal. Older ones may be deleted any time.
        read(names.subList(first, Math.min(end + 1, names.size())), 0, end - first, untilMicros, visitor);
    }

    /** The hours that have at least one file, oldest first. */
    public List<Instant> hours() throws IOException {
        return SegmentName.list(dir).stream()
                .map(name -> Instant.EPOCH.plus(name.hourStartMicros(), ChronoUnit.MICROS))
                .distinct()
                .toList();
    }

    private boolean hasRecords(SegmentName name) throws IOException {
        try (Window file = new Window(name)) {
            return file.nextValidRecord(Math.min(SegmentHeader.BYTES, file.size)) >= 0;
        }
    }

    /** Reads the files from {@code first} up to {@code end}, each until the first record after {@code untilMicros}. */
    private void read(List<SegmentName> names, int first, int end, long untilMicros, Visitor visitor)
            throws IOException {
        read(names, first, end, Long.MIN_VALUE, untilMicros, visitor);
    }

    /** May skip records before {@code fromMicros}. */
    private void read(List<SegmentName> names, int first, int end, long fromMicros, long untilMicros, Visitor visitor)
            throws IOException {
        visitor.files(end - first);
        List<SegmentHeader> headers = new ArrayList<>(names.size());
        for (SegmentName name : names) {
            headers.add(header(name));
        }
        for (int i = first; i < end; i++) {
            SegmentHeader header = headers.get(i);
            SegmentHeader following = i + 1 < headers.size() ? headers.get(i + 1) : null;
            if (header == null) {
                SegmentHeader before = i > 0 ? headers.get(i - 1) : null;
                boolean midBoot = before != null && following != null && before.bootId() == following.bootId();
                try (Window file = new Window(names.get(i))) {
                    boolean torn = !midBoot && file.nextValidRecord(0) < 0;
                    if (!torn) {
                        visitor.segment(
                                names.get(i).toString(),
                                midBoot ? before.bootId() : UNKNOWN_BOOT,
                                midBoot ? before.shardCount() : 0);
                        readRecords(names.get(i), file, 0, false, untilMicros, visitor);
                    } else {
                        visitor.damage(
                                new Damage(Damage.Kind.TORN_TAIL, names.get(i).toString(), 0, file.size));
                    }
                }
                continue;
            }
            // An unreadable header after this one means a boot died while creating a file: possibly this one's.
            boolean lastOfBoot = following == null || following.bootId() != header.bootId();
            visitor.segment(names.get(i).toString(), header.bootId(), header.shardCount());
            try (Window file = new Window(names.get(i))) {
                long from = names.get(i).hourStartMicros() < fromMicros
                        ? file.shortlyBefore(fromMicros)
                        : SegmentHeader.BYTES;
                readRecords(names.get(i), file, from, lastOfBoot, untilMicros, visitor);
            }
        }
    }

    private SegmentHeader header(SegmentName name) throws IOException {
        try (Window file = new Window(name)) {
            return file.load(0, SegmentHeader.BYTES) ? SegmentHeader.decode(file.view(0)) : null;
        }
    }

    private static void readRecords(
            SegmentName name, Window file, long from, boolean mayBeTorn, long untilMicros, Visitor visitor)
            throws IOException {
        long pos = from;
        while (pos < file.size) {
            int length = file.validRecordAt(pos);
            if (length > 0) {
                JournaledEvent event;
                try {
                    event = RecordCodec.decode(file.buffer, file.index(pos));
                } catch (JournalFormatException e) {
                    throw new JournalFormatException(name + " at byte " + pos + ": " + e.getMessage());
                }
                if (event.receiveMicros() > untilMicros) {
                    return;
                }
                if (event instanceof JournaledDecision decision) {
                    visitor.decision(decision);
                } else {
                    visitor.other(event);
                }
                pos += length;
                continue;
            }
            long resume = file.nextValidRecord(pos + 1);
            boolean torn = resume < 0 && mayBeTorn;
            long end = resume < 0 ? file.size : resume;
            visitor.damage(
                    new Damage(torn ? Damage.Kind.TORN_TAIL : Damage.Kind.CORRUPTION, name.toString(), pos, end - pos));
            pos = end;
        }
    }

    /** A sliding view of one file, always big enough for a whole record. */
    private final class Window implements AutoCloseable {

        private final FileChannel channel;
        private final long size;
        private final ByteBuffer buffer =
                ByteBuffer.allocate(WINDOW_BYTES).order(ByteOrder.LITTLE_ENDIAN).limit(0);
        private long start;

        Window(SegmentName name) throws IOException {
            this.channel = FileChannel.open(name.in(dir), StandardOpenOption.READ);
            this.size = channel.size();
        }

        /** Makes sure {@code bytes} bytes from {@code pos} are in the buffer, or as many as the file has. */
        boolean load(long pos, int bytes) throws IOException {
            long wanted = Math.min(bytes, size - pos);
            if (pos < start || pos + wanted > start + buffer.limit()) {
                buffer.clear();
                start = pos;
                while (buffer.hasRemaining() && channel.read(buffer, start + buffer.position()) > 0) {
                    // until the buffer is full or the file ends
                }
                buffer.flip();
            }
            return pos + bytes <= start + buffer.limit();
        }

        int index(long pos) {
            return (int) (pos - start);
        }

        ByteBuffer view(long pos) {
            return buffer.slice(index(pos), buffer.limit() - index(pos)).order(ByteOrder.LITTLE_ENDIAN);
        }

        int validRecordAt(long pos) throws IOException {
            load(pos, RecordCodec.MAX_RECORD_BYTES);
            return RecordCodec.validRecordAt(buffer, index(pos));
        }

        /** Where the next valid record starts at or after {@code from}, or -1. Slow, but rarely needed. */
        long nextValidRecord(long from) throws IOException {
            for (long pos = from; pos < size; pos++) {
                if (validRecordAt(pos) > 0) {
                    return pos;
                }
            }
            return -1;
        }

        /** Where a record starts that is less than {@code micros}, but not much. Or the first one. */
        long shortlyBefore(long micros) throws IOException {
            long before = SegmentHeader.BYTES;
            long after = size;
            while (after - before > SEARCH_BYTES) {
                long middle = before + (after - before) / 2;
                long record = nextValidRecord(middle);
                if (record < 0 || record >= after || RecordCodec.receiveMicros(buffer, index(record)) >= micros) {
                    after = middle;
                } else {
                    before = record;
                }
            }
            return before;
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }
}
