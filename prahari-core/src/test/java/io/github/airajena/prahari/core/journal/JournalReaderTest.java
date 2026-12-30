package io.github.airajena.prahari.core.journal;

import static io.github.airajena.prahari.core.journal.Journals.HOUR;
import static io.github.airajena.prahari.core.journal.Journals.decisions;
import static io.github.airajena.prahari.core.journal.Journals.read;
import static io.github.airajena.prahari.core.journal.Journals.segment;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.journal.JournalReader.Damage;
import io.github.airajena.prahari.core.journal.JournalReader.Damage.Kind;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Torn ends are quiet, damage is loud, and neither stops the reader (FR-39). */
class JournalReaderTest {

    private static final SegmentName FIRST = new SegmentName(HOUR, 0);
    private static final SegmentName SECOND = new SegmentName(HOUR + SegmentName.HOUR_MICROS, 0);

    @TempDir
    Path dir;

    private static List<Long> range(int from, int to) {
        return LongStream.range(from, to).boxed().toList();
    }

    @Test
    void anEmptyOrMissingDirectoryHasNoRecords() throws IOException {
        assertThat(read(dir).decisions).isEmpty();
        assertThat(read(dir.resolve("missing")).decisions).isEmpty();
    }

    @Test
    void aFileCutAnywhereInItsLastRecordGivesAllTheOthers() throws IOException {
        List<Long> offsets = segment(dir, FIRST, 1, decisions(0, 100));
        byte[] whole = Files.readAllBytes(FIRST.in(dir));
        long lastStart = offsets.get(99);
        for (int size = (int) lastStart; size < whole.length; size++) {
            Files.write(FIRST.in(dir), Arrays.copyOf(whole, size));
            Journals.Contents got = read(dir);
            assertThat(got.sequences()).isEqualTo(range(0, 99));
            if (size == lastStart) {
                assertThat(got.damage).isEmpty();
            } else {
                assertThat(got.damage)
                        .containsExactly(new Damage(Kind.TORN_TAIL, FIRST.toString(), lastStart, size - lastStart));
            }
        }
    }

    @Test
    void aFileCutInsideItsHeaderIsATornTail() throws IOException {
        segment(dir, FIRST, 1, decisions(0, 3));
        segment(dir, SECOND, 2, decisions(3, 5));
        byte[] whole = Files.readAllBytes(SECOND.in(dir));
        for (int size : new int[] {0, 1, 40, 63}) {
            Files.write(SECOND.in(dir), Arrays.copyOf(whole, size));
            Journals.Contents got = read(dir);
            assertThat(got.sequences()).isEqualTo(range(0, 3));
            assertThat(got.damage).containsExactly(new Damage(Kind.TORN_TAIL, SECOND.toString(), 0, size));
        }
    }

    @Test
    void aTailOfZerosIsTorn() throws IOException {
        List<Long> offsets = segment(dir, FIRST, 1, decisions(0, 5));
        byte[] whole = Files.readAllBytes(FIRST.in(dir));
        Files.write(FIRST.in(dir), Arrays.copyOf(whole, whole.length + 10_000));
        Journals.Contents got = read(dir);
        assertThat(got.sequences()).isEqualTo(range(0, 5));
        assertThat(got.damage).containsExactly(new Damage(Kind.TORN_TAIL, FIRST.toString(), offsets.get(5), 10_000));
    }

    @Test
    void damageInTheMiddleIsReportedAndOnlyThatRecordIsLost() throws IOException {
        List<Long> offsets = segment(dir, FIRST, 1, decisions(0, 1_000));
        byte[] whole = Files.readAllBytes(FIRST.in(dir));
        Random random = new Random(3);
        int from = offsets.get(500).intValue();
        int length = offsets.get(501).intValue() - from;
        for (int i = 0; i < 50; i++) {
            byte[] bad = whole.clone();
            bad[from + random.nextInt(length)] ^= (byte) (1 << random.nextInt(8));
            Files.write(FIRST.in(dir), bad);
            Journals.Contents got = read(dir);
            assertThat(got.decisions).hasSize(999);
            assertThat(got.sequences()).doesNotContain(500L);
            assertThat(got.damage).containsExactly(new Damage(Kind.CORRUPTION, FIRST.toString(), from, length));
        }
    }

    @Test
    void aBadEndIsCorruptionIfTheSameBootWroteAnotherFileAfterIt() throws IOException {
        List<Long> offsets = segment(dir, FIRST, 1, decisions(0, 5));
        byte[] cut =
                Arrays.copyOf(Files.readAllBytes(FIRST.in(dir)), offsets.get(5).intValue() - 3);
        Files.write(FIRST.in(dir), cut);

        segment(dir, SECOND, 1, decisions(5, 8));
        assertThat(read(dir).damage)
                .singleElement()
                .satisfies(d -> assertThat(d.kind()).isEqualTo(Kind.CORRUPTION));

        segment(dir, SECOND, 2, decisions(5, 8));
        Journals.Contents afterRestart = read(dir);
        assertThat(afterRestart.damage)
                .singleElement()
                .satisfies(d -> assertThat(d.kind()).isEqualTo(Kind.TORN_TAIL));
        assertThat(afterRestart.sequences()).containsExactly(0L, 1L, 2L, 3L, 5L, 6L, 7L);
    }

    @Test
    void aDamagedHeaderDoesNotHideTheRecordsBehindIt() throws IOException {
        segment(dir, FIRST, 1, decisions(0, 5));
        byte[] bytes = Files.readAllBytes(FIRST.in(dir));
        bytes[20] ^= 1;
        Files.write(FIRST.in(dir), bytes);
        Journals.Contents got = read(dir);
        assertThat(got.sequences()).isEqualTo(range(0, 5));
        assertThat(got.damage).containsExactly(new Damage(Kind.CORRUPTION, FIRST.toString(), 0, 64));
    }

    /** Cut and flip at random. Every record that was not hit must come back, in order, and nothing else. */
    @Test
    void randomDamageNeverInventsOrLosesOtherRecords() throws IOException {
        List<Long> offsets = segment(dir, FIRST, 1, decisions(0, 60));
        byte[] whole = Files.readAllBytes(FIRST.in(dir));
        for (long seed = 0; seed < 400; seed++) {
            Random random = new Random(seed);
            int size = 64 + random.nextInt(whole.length - 63);
            byte[] bad = Arrays.copyOf(whole, size);
            int flipAt = 64 + random.nextInt(whole.length - 64);
            if (flipAt < size) {
                bad[flipAt] ^= (byte) (1 << random.nextInt(8));
            }
            Files.write(FIRST.in(dir), bad);
            List<Long> expected = LongStream.range(0, 60)
                    .filter(i -> offsets.get((int) i + 1) <= size)
                    .filter(i -> flipAt >= size || flipAt < offsets.get((int) i) || flipAt >= offsets.get((int) i + 1))
                    .boxed()
                    .toList();
            assertThat(read(dir).sequences()).as("seed %d", seed).isEqualTo(expected);
        }
    }

    @Test
    void filesAreReadByHourThenRestartNumber() throws IOException {
        for (int restart : new int[] {10, 2, 0}) {
            segment(dir, new SegmentName(HOUR, restart), restart, decisions(restart, restart + 1));
        }
        segment(dir, SECOND, 99, decisions(50, 51));
        Files.writeString(dir.resolve("notes.txt"), "not a segment");
        assertThat(read(dir).sequences()).containsExactly(0L, 2L, 10L, 50L);
        assertThat(FIRST.toString()).isEqualTo("journal-2025-12-17T19.seg");
        assertThat(new SegmentName(HOUR, 1).toString()).isEqualTo("journal-2025-12-17T19.r1.seg");
    }

    @Test
    void aFileFromANewerBuildStopsTheReaderWithAClearMessage() throws IOException {
        List<Long> offsets = segment(dir, FIRST, 1, decisions(0, 2));
        byte[] whole = Files.readAllBytes(FIRST.in(dir));
        int start = offsets.get(1).intValue();
        byte[] newer = RecordCodecTest.reframe(Arrays.copyOfRange(whole, start, whole.length), 0, 9);
        System.arraycopy(newer, 0, whole, start, newer.length);
        Files.write(FIRST.in(dir), whole);
        assertThatThrownBy(() -> read(dir))
                .isInstanceOf(JournalFormatException.class)
                .hasMessageContaining(FIRST.toString())
                .hasMessageContaining("version 9");
    }

    @Test
    void readingFromAMomentSkipsMostOfWhatCameBefore() throws IOException {
        int all = 5_000;
        segment(dir, new SegmentName(HOUR - SegmentName.HOUR_MICROS, 0), 1, decisions(1, 2));
        List<Long> offsets = segment(dir, new SegmentName(HOUR, 0), 1, decisions(0, all));
        long recordBytes = offsets.get(1) - offsets.get(0);
        for (int from = 0; from < all; from += 333) {
            Journals.Contents contents = new Journals.Contents();
            assertThat(new JournalReader(dir).readFrom(HOUR + from, contents)).isTrue();
            long first = contents.sequences().getFirst();
            assertThat(first).isBetween(Math.max(0, from - (1 << 16) / recordBytes - 2), (long) from);
            assertThat(contents.sequences())
                    .containsExactlyElementsOf(
                            LongStream.range(first, all).boxed().toList());
            assertThat(contents.damage).isEmpty();
        }

        long earlier = HOUR - 23 * SegmentName.HOUR_MICROS;
        Journals.Contents everything = new Journals.Contents();
        assertThat(new JournalReader(dir).readFrom(earlier, everything))
                .as("the journal starts later than that")
                .isTrue();
        assertThat(everything.sequences()).hasSize(all + 1);
        segment(dir, new SegmentName(HOUR - 30 * SegmentName.HOUR_MICROS, 0), 1, decisions(1, 2));
        assertThat(new JournalReader(dir).readFrom(earlier, new Journals.Contents()))
                .as("the last day starts later than that, and there is an older hour")
                .isFalse();
    }
}
