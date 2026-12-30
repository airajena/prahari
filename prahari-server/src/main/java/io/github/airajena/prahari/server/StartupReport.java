package io.github.airajena.prahari.server;

import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.replay.CounterReplay;
import io.github.airajena.prahari.core.replay.Recovery;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Tells the log and the metrics how the last start went: how long it took and what was in the journal. */
@Component
class StartupReport {

    private static final Logger LOG = LoggerFactory.getLogger(StartupReport.class);

    /** After a crash each shard has a gap or two. A badly damaged journal has thousands. */
    private static final int MAX_LINES = 20;

    private final MeterRegistry metrics;
    private final Counter tornTails;
    private final Counter corruptions;
    private final Counter skippedBytes;
    private final Counter gaps;
    private final Counter unknownRuleSets;
    private final Counter unknownShardSeqs;
    private final Counter unusedSnapshots;
    private volatile boolean done;
    private volatile long records;
    private volatile int snapshots;

    StartupReport(MeterRegistry metrics) {
        this.metrics = metrics;
        tornTails = metrics.counter("prahari.journal.corrupt.records", "kind", "torn_tail");
        corruptions = metrics.counter("prahari.journal.corrupt.records", "kind", "mid_file");
        skippedBytes = metrics.counter("prahari.journal.skipped.bytes");
        gaps = metrics.counter("prahari.recompute.shard.gaps");
        unknownRuleSets = metrics.counter("prahari.recompute.unknown.rule.set");
        unknownShardSeqs = metrics.counter("prahari.recompute.unknown.seq");
        unusedSnapshots = metrics.counter("prahari.snapshot.load.failures");
        Gauge.builder("prahari.recovery.snapshots", () -> snapshots).register(metrics);
        Gauge.builder("prahari.recovery.in.progress", () -> done ? 0 : 1).register(metrics);
        Gauge.builder("prahari.recovery.records.replayed", () -> records).register(metrics);
    }

    void phaseDone(String phase, long nanos) {
        double seconds = nanos / 1e9;
        Gauge.builder("prahari.recovery.duration", () -> seconds)
                .baseUnit("seconds")
                .tag("phase", phase)
                .register(metrics);
        LOG.atInfo()
                .addKeyValue("phase", phase)
                .addKeyValue("seconds", seconds)
                .log("recovery_phase_done: {} in {} ms", phase, nanos / 1_000_000);
    }

    void allDone(long nanos) {
        phaseDone("total", nanos);
        done = true;
    }

    void journalRead(Recovery.Report report) {
        records = report.decisions();
        snapshots = report.snapshots();
        unusedSnapshots.increment(report.snapshotProblems().size());
        report.snapshotProblems().stream()
                .limit(MAX_LINES)
                .forEach(problem -> LOG.warn("snapshot_not_used: {}", problem));
        for (JournalReader.Damage damage : report.damage()) {
            (damage.kind() == JournalReader.Damage.Kind.TORN_TAIL ? tornTails : corruptions).increment();
            skippedBytes.increment(damage.bytes());
        }
        gaps.increment(report.gaps().size());
        unknownRuleSets.increment(report.unknownRuleSets());
        unknownShardSeqs.increment(report.unknownShardSeqs());

        report.damage().stream().limit(MAX_LINES).forEach(StartupReport::log);
        report.gaps().stream().limit(MAX_LINES).forEach(StartupReport::log);
        if (report.unknownRuleSets() > 0) {
            LOG.error(
                    "unknown_rule_sets: {} decisions were made with rule sets that Postgres does not have. Some"
                            + " counters may be wrong. Is this an old copy of the database?",
                    report.unknownRuleSets());
        }
        LOG.info(
                "recovery_done: {} snapshots, {} decisions and {} remembered answers in {} ms, {} gaps, {} damaged"
                        + " places",
                report.snapshots(),
                report.decisions(),
                report.answersRemembered(),
                report.took().toMillis(),
                report.gaps().size(),
                report.damage().size());
    }

    private static void log(JournalReader.Damage damage) {
        boolean tornTail = damage.kind() == JournalReader.Damage.Kind.TORN_TAIL;
        (tornTail ? LOG.atWarn() : LOG.atError())
                .addKeyValue("file", damage.file())
                .addKeyValue("offset", damage.offset())
                .addKeyValue("bytes", damage.bytes())
                .log(
                        "{}: skipped {} bytes at {} of {}",
                        tornTail ? "journal_torn_tail_skipped" : "journal_corruption",
                        damage.bytes(),
                        damage.offset(),
                        damage.file());
    }

    private static void log(CounterReplay.Gap gap) {
        LOG.warn("counter_gap: {}", gap);
    }
}
