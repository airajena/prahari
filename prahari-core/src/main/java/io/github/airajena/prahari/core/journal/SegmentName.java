package io.github.airajena.prahari.core.journal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The name of a segment file: {@code journal-2026-12-24T10.seg}, or {@code journal-2026-12-24T10.r1.seg}
 * for a second file in the same hour. Sorted by hour, then by restart number.
 */
record SegmentName(long hourStartMicros, int restart) implements Comparable<SegmentName> {

    static final long HOUR_MICROS = TimeUnit.HOURS.toMicros(1);

    private static final Pattern PATTERN =
            Pattern.compile("journal-(\\d{4}-\\d{2}-\\d{2}T\\d{2})(?:\\.r(\\d{1,9}))?\\.seg");
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH");
    private static final DateTimeFormatter HOUR_MINUTE = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm");

    static long hourOf(long micros) {
        return micros - Math.floorMod(micros, HOUR_MICROS);
    }

    /** Returns {@code null} if the file is not a journal segment. */
    static SegmentName parse(String fileName) {
        Matcher m = PATTERN.matcher(fileName);
        if (!m.matches()) {
            return null;
        }
        long seconds = LocalDateTime.parse(m.group(1) + ":00", HOUR_MINUTE).toEpochSecond(ZoneOffset.UTC);
        return new SegmentName(
                TimeUnit.SECONDS.toMicros(seconds), m.group(2) == null ? 0 : Integer.parseInt(m.group(2)));
    }

    /** All segments of a journal directory in reading order. A missing directory has none. */
    static List<SegmentName> list(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(f -> parse(f.getFileName().toString()))
                    .filter(Objects::nonNull)
                    .sorted()
                    .toList();
        } catch (NoSuchFileException e) {
            return List.of();
        }
    }

    /** The first unused name for this hour. */
    static SegmentName next(Path dir, long hourStartMicros) throws IOException {
        int restart = 0;
        for (SegmentName used : list(dir)) {
            if (used.hourStartMicros == hourStartMicros) {
                restart = used.restart + 1;
            }
        }
        return new SegmentName(hourStartMicros, restart);
    }

    Path in(Path dir) {
        return dir.resolve(toString());
    }

    @Override
    public int compareTo(SegmentName other) {
        return Comparator.comparingLong(SegmentName::hourStartMicros)
                .thenComparingInt(SegmentName::restart)
                .compare(this, other);
    }

    @Override
    public String toString() {
        String hour =
                HOUR.format(Instant.ofEpochSecond(hourStartMicros / 1_000_000).atOffset(ZoneOffset.UTC));
        return "journal-" + hour + (restart == 0 ? "" : ".r" + restart) + ".seg";
    }
}
