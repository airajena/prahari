package io.github.airajena.prahari.server;

import io.github.airajena.prahari.core.journal.JournalListener;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Counts and logs what the journal writer does. */
final class JournalMetrics implements JournalListener {

    private static final Logger LOG = LoggerFactory.getLogger(JournalMetrics.class);

    private final DistributionSummary batchRecords;
    private final Timer sync;
    private final Timer commitDelay;
    private final Counter bytes;
    private final Counter records;
    private final Counter errors;

    JournalMetrics(MeterRegistry metrics) {
        batchRecords = DistributionSummary.builder("prahari.journal.batch.records")
                .serviceLevelObjectives(1, 2, 4, 8, 16, 32, 64, 128, 256)
                .register(metrics);
        sync = timer(metrics, "prahari.journal.fsync", 100, 500, 1_000, 2_000, 5_000, 10_000, 20_000, 50_000, 100_000);
        // Finer around 5 ms, the time between two syncs, because nearly every delay is a little above that.
        commitDelay = timer(
                metrics,
                "prahari.journal.commit.delay",
                1_000,
                2_000,
                5_000,
                6_000,
                7_000,
                8_000,
                10_000,
                15_000,
                20_000,
                50_000,
                100_000);
        bytes = metrics.counter("prahari.journal.bytes.written");
        records = metrics.counter("prahari.journal.records.written", "type", "DECISION");
        errors = metrics.counter("prahari.journal.write.errors");
    }

    private static Timer timer(MeterRegistry metrics, String name, long... micros) {
        return Timer.builder(name)
                .serviceLevelObjectives(LongStream.of(micros)
                        .mapToObj(bound -> Duration.ofNanos(bound * 1_000))
                        .toArray(Duration[]::new))
                .register(metrics);
    }

    @Override
    public void committed(int count, long size, long syncNanos, long oldestWaitNanos) {
        batchRecords.record(count);
        sync.record(syncNanos, TimeUnit.NANOSECONDS);
        commitDelay.record(oldestWaitNanos, TimeUnit.NANOSECONDS);
        bytes.increment(size);
        records.increment(count);
    }

    @Override
    public void writeFailed(IOException error) {
        errors.increment();
        // The writer tries again after a second, so this cannot flood the log.
        LOG.error("journal_write_failed: {}", error.toString());
    }

    @Override
    public void segmentDeleted(String fileName) {
        LOG.info("journal_segment_deleted: {}", fileName);
    }
}
