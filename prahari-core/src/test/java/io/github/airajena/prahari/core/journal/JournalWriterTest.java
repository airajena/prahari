package io.github.airajena.prahari.core.journal;

import static io.github.airajena.prahari.core.decision.Engines.PATIENT;
import static io.github.airajena.prahari.core.decision.Engines.live;
import static io.github.airajena.prahari.core.decision.Engines.payment;
import static io.github.airajena.prahari.core.decision.Engines.rules;
import static io.github.airajena.prahari.core.journal.Journals.HOUR;
import static io.github.airajena.prahari.core.journal.Journals.read;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.DecisionRecord;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.decision.JournalQueue;
import io.github.airajena.prahari.core.decision.OutcomeRecord;
import io.github.airajena.prahari.core.decision.PaymentOutcome;
import io.github.airajena.prahari.core.decision.ShardTouch;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleSet;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Group commit and disk failures, on one thread with a clock and a disk the test controls. */
class JournalWriterTest {

    private static final RuleSet RULES = rules(1, PATIENT, live("BIG", "txn.amount > 10000", RuleAction.REVIEW));

    @TempDir
    Path dir;

    private final JournalQueue queue = new JournalQueue(QueueType.DEFAULT, 1_024, FaultHooks.NONE);
    private final FakeDisk disk = new FakeDisk();
    private final List<Integer> commits = new ArrayList<>();
    private final List<IOException> failures = new ArrayList<>();
    private long nanos = 1_000;
    private JournalWriter writer;

    @BeforeEach
    void open() throws IOException {
        writer = newWriter(7);
    }

    private JournalWriter newWriter(long bootId) throws IOException {
        JournalListener listener = new JournalListener() {
            @Override
            public void committed(int records, long bytes, long syncNanos, long oldestWaitNanos) {
                commits.add(records);
            }

            @Override
            public void writeFailed(IOException error) {
                failures.add(error);
            }
        };
        return new JournalWriter(queue, JournalConfig.in(dir), 4, bootId, listener, disk, () -> nanos);
    }

    private void handOver(long sequence, long receiveMicros) {
        assertThat(queue.reserve()).isTrue();
        queue.publish(new DecisionRecord(
                payment("req-" + sequence, "U1", "P1", 100),
                5,
                receiveMicros,
                new Decision(sequence, DecisionAction.ALLOW, List.of(), 1, 0, Fallback.NONE, false),
                RULES,
                RULES.newFacts(),
                List.of(),
                List.of(),
                true,
                true,
                List.of(),
                10,
                5,
                nanos));
    }

    private void handOver(int from, int to) {
        for (int i = from; i < to; i++) {
            handOver(i, HOUR + i);
        }
    }

    private void runUntilIdle() {
        while (writer.step()) {
            // until there is nothing left to do now
        }
    }

    private void passMillis(long millis) {
        nanos += TimeUnit.MILLISECONDS.toNanos(millis);
    }

    private static List<Long> range(int from, int to) {
        return LongStream.range(from, to).boxed().toList();
    }

    /** Otherwise the first answers would wait in memory for the file, and a crash would lose them all. */
    @Test
    void theFirstFileIsOnDiskBeforeTheStartIsOver() throws IOException {
        writer.start(HOUR + 5);
        disk.cutPower();
        assertThat(SegmentName.list(dir)).containsExactly(new SegmentName(HOUR, 0));
        assertThat(Files.size(new SegmentName(HOUR, 0).in(dir))).isEqualTo(SegmentHeader.BYTES);
        writer.close();
    }

    @Test
    void aStartOnAFullDiskIsTriedAgain() throws IOException {
        disk.full = true;
        writer.start(HOUR);
        assertThat(failures).hasSize(1);
        disk.full = false;
        handOver(0, 3);
        passMillis(1_000);
        writer.close();
        assertThat(read(dir).decisions).hasSize(3);
    }

    @Test
    void syncsFiveMillisecondsAfterTheOldestRecord() {
        handOver(0, 1);
        runUntilIdle();
        passMillis(4);
        handOver(1, 3);
        runUntilIdle();
        assertThat(commits).isEmpty();
        passMillis(1);
        runUntilIdle();
        assertThat(commits).containsExactly(3);
    }

    @Test
    void theLagIsTheAgeOfTheOldestRecordThatIsNotOnDisk() {
        assertThat(writer.lagNanos()).isZero();
        handOver(0, 2);
        runUntilIdle();
        passMillis(3);
        assertThat(writer.lagNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(3));
        passMillis(2);
        runUntilIdle();
        assertThat(writer.lagNanos()).isZero();
    }

    /** Kafka is told that an outcome is done only then. */
    @Test
    void anOutcomeIsOnDiskOnlyAfterTheSync() {
        handOverOutcome(0, 1, 40);
        handOverOutcome(1, 1, 41);
        handOverOutcome(2, 0, 7);
        runUntilIdle();
        assertThat(writer.outcomesOnDisk()).isEmpty();
        disk.syncFails = true;
        passMillis(5);
        runUntilIdle();
        assertThat(failures).isNotEmpty();
        assertThat(writer.outcomesOnDisk()).isEmpty();

        disk.syncFails = false;
        passMillis(1_000);
        runUntilIdle();
        assertThat(writer.outcomesOnDisk()).isEqualTo(Map.of(0, 7L, 1, 41L));

        handOverOutcome(3, 1, 42);
        passMillis(5);
        runUntilIdle();
        assertThat(writer.outcomesOnDisk()).isEqualTo(Map.of(0, 7L, 1, 42L));
    }

    private void handOverOutcome(long sequence, int partition, long offset) {
        PaymentOutcome outcome =
                new PaymentOutcome(EventType.FAILED, "r", "U1", "D1", "P1", 100, HOUR, partition, offset);
        assertThat(queue.reserve()).isTrue();
        queue.publish(new OutcomeRecord(
                sequence, HOUR + sequence, 1, outcome, List.of(new ShardTouch(0, sequence, List.of())), nanos));
    }

    @Test
    void syncsEarlyAt256Records() {
        handOver(0, 600);
        runUntilIdle();
        assertThat(commits).containsExactly(256, 256);
        passMillis(5);
        runUntilIdle();
        assertThat(commits).containsExactly(256, 256, 88);
    }

    @Test
    void aKilledProcessKeepsRecordsThatWereNotSyncedYet() throws IOException {
        handOver(0, 3);
        runUntilIdle();
        assertThat(commits).isEmpty();
        assertThat(read(dir).sequences()).isEqualTo(range(0, 3));
    }

    @Test
    void aPowerCutLosesOnlyWhatWasNotSynced() throws IOException {
        Random random = new Random(11);
        int handedOver = 0;
        for (int i = 0; i < 200; i++) {
            int next = handedOver + random.nextInt(60);
            handOver(handedOver, next);
            handedOver = next;
            runUntilIdle();
            passMillis(random.nextInt(4));
            runUntilIdle();
        }
        disk.cutPower();
        int durable = commits.stream().mapToInt(Integer::intValue).sum();
        Journals.Contents got = read(dir);
        assertThat(got.sequences()).isEqualTo(range(0, durable));
        assertThat(got.damage).isEmpty();
        assertThat(handedOver - durable).as("at most about 5 ms of traffic").isLessThan(256);
    }

    @Test
    void startsANewFileEachHourAndPutsLateRecordsInTheNewerOne() throws IOException {
        long nextHour = HOUR + SegmentName.HOUR_MICROS;
        handOver(1, nextHour - 1);
        handOver(2, nextHour);
        handOver(3, nextHour - 5); // waited for a slow shard
        runUntilIdle();
        writer.close();
        Journals.Contents got = read(dir);
        assertThat(got.files).containsExactly("journal-2025-12-17T19.seg", "journal-2025-12-17T20.seg");
        assertThat(got.sequences()).containsExactly(1L, 2L, 3L);
        assertThat(commits).containsExactly(1, 2);
    }

    @Test
    void aRestartNeverAppendsToAnOldFile() throws IOException {
        handOver(0, 2);
        writer.close();
        writer = newWriter(8);
        handOver(2, 4);
        writer.close();
        Journals.Contents got = read(dir);
        assertThat(got.files).containsExactly("journal-2025-12-17T19.seg", "journal-2025-12-17T19.r1.seg");
        assertThat(got.boots).containsExactly(7L, 8L);
        assertThat(got.sequences()).isEqualTo(range(0, 4));
    }

    @Test
    void aFullDiskLosesNothingAndEveryRecordIsWrittenOnceSpaceReturns() throws IOException {
        handOver(0, 10);
        runUntilIdle();
        passMillis(5);
        runUntilIdle();

        disk.full = true;
        handOver(10, 500);
        runUntilIdle();
        for (int second = 0; second < 5; second++) {
            passMillis(1_000);
            runUntilIdle();
        }
        assertThat(failures).hasSizeGreaterThan(4);
        assertThat(commits).containsExactly(10);
        assertThat(queue.size())
                .as("records wait in the queue, so requests get turned away")
                .isPositive();

        disk.full = false;
        passMillis(1_000);
        runUntilIdle();
        writer.close();
        Journals.Contents got = read(dir);
        assertThat(got.sequences()).isEqualTo(range(0, 500));
        assertThat(got.damage).as("the half-written part was cut off").isEmpty();
        assertThat(got.files).hasSize(2);
    }

    @Test
    void aFailedSyncWritesTheWholeBatchAgainInANewFile() throws IOException {
        handOver(0, 3);
        runUntilIdle();
        disk.syncFails = true;
        passMillis(5);
        runUntilIdle();
        assertThat(failures).hasSize(1);
        disk.syncFails = false;
        runUntilIdle();
        assertThat(commits).as("waits a second first").isEmpty();
        passMillis(1_000);
        runUntilIdle();
        assertThat(commits).containsExactly(3);
        disk.cutPower();
        assertThat(read(dir).sequences()).isEqualTo(range(0, 3));
    }

    @Test
    void aDiskThatIsFullFromTheStartIsAlsoRetried() throws IOException {
        disk.full = true;
        handOver(0, 3);
        runUntilIdle();
        assertThat(failures).isNotEmpty();
        disk.full = false;
        writer.close();
        assertThat(read(dir).sequences()).isEqualTo(range(0, 3));
    }

    @Test
    void closingWithABrokenDiskSaysHowManyRecordsAreLost() {
        disk.full = true;
        handOver(0, 5);
        assertThatThrownBy(() -> writer.close())
                .isInstanceOf(IOException.class)
                .hasMessage("5 journal records could not be written");
    }

    @Test
    void deletesExpiredSegmentsAndMoreIfTheDiskIsLowButNeverTheLast48Hours() throws IOException {
        for (int hoursAgo : new int[] {200, 170, 169, 168, 100, 50, 49, 48, 1}) {
            Files.write(new SegmentName(HOUR - hoursAgo * SegmentName.HOUR_MICROS, 0).in(dir), new byte[10]);
        }
        Files.writeString(dir.resolve("notes.txt"), "keep me");
        List<String> deleted = new ArrayList<>();
        JournalListener listener = new JournalListener() {
            @Override
            public void segmentDeleted(String fileName) {
                deleted.add(fileName);
            }
        };
        Duration week = Duration.ofDays(7);
        long roomy = 1L << 40;
        long aBacktestReadsFrom = HOUR - 169 * SegmentName.HOUR_MICROS;
        JournalRetention.sweep(dir, HOUR, week, aBacktestReadsFrom, new JournalRetention.Disk(1, roomy), listener);
        assertThat(deleted).as("a segment that is being read stays").hasSize(2);
        deleted.clear();
        Files.write(new SegmentName(HOUR - 200 * SegmentName.HOUR_MICROS, 0).in(dir), new byte[10]);
        Files.write(new SegmentName(HOUR - 170 * SegmentName.HOUR_MICROS, 0).in(dir), new byte[10]);
        JournalRetention.sweep(dir, HOUR, week, Long.MAX_VALUE, new JournalRetention.Disk(roomy, roomy), listener);
        assertThat(deleted).as("older than 168 hours after their hour ended").hasSize(2);

        JournalRetention.sweep(dir, HOUR, week, Long.MAX_VALUE, new JournalRetention.Disk(1, roomy), listener);
        assertThat(SegmentName.list(dir))
                .extracting(s -> (HOUR - s.hourStartMicros()) / SegmentName.HOUR_MICROS)
                .containsExactly(49L, 48L, 1L);
        assertThat(dir.resolve("notes.txt")).exists();
    }
}
