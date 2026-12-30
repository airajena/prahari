package io.github.airajena.prahari.server.backtest;

import io.github.airajena.prahari.core.backtest.BacktestException;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.journal.JournaledEvent;
import io.github.airajena.prahari.core.replay.CounterBackfill;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.server.EngineHost;
import io.github.airajena.prahari.server.rules.Publisher;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Fills new counters from the journal while decisions go on (03 §14.4). Runs on the thread of {@link BacktestWorker}. */
@Component
class BackfillRunner {

    private static final Logger LOG = LoggerFactory.getLogger(BackfillRunner.class);

    /** Most memory for the counters of a job. */
    private static final long MAX_BYTES = 300L << 20;

    /** By then every event from before the publish is in the journal. */
    private static final Duration SETTLED = Duration.of(CounterBackfill.HORIZON_MICROS, ChronoUnit.MICROS);

    private static final long CHECK_EVERY = 64;
    private static final long WAIT_MILLIS = 20;

    private final BackfillStore store;
    private final EngineHost host;
    private final Publisher publisher;
    private final Throttle throttle;
    private final Map<String, Timer> durations = new HashMap<>();

    BackfillRunner(
            BackfillStore store, EngineHost host, Publisher publisher, Throttle throttle, MeterRegistry metrics) {
        this.store = store;
        this.host = host;
        this.publisher = publisher;
        this.throttle = throttle;
        for (String result : List.of("success", "failed")) {
            durations.put(
                    result,
                    Timer.builder("prahari.backfill.duration")
                            .tag("result", result)
                            .serviceLevelObjectives(IntStream.of(1, 5, 15, 30, 60, 300, 900, 3_600)
                                    .mapToObj(Duration::ofSeconds)
                                    .toArray(Duration[]::new))
                            .register(metrics));
        }
    }

    private static final class Progress {
        long records;
        long keys;
    }

    /** @param stopping the process ends. The job stays RUNNING and begins again at the next start */
    void run(BackfillJob job, BooleanSupplier stopping) {
        long started = System.nanoTime();
        Progress progress = new Progress();
        LOG.atInfo()
                .addKeyValue("jobId", job.name())
                .addKeyValue("ruleId", job.ruleId())
                .addKeyValue("actor", job.requestedBy())
                .log("backfill_started: {} for {}: {}", job.name(), job.ruleId(), job.counters());
        String failure = null;
        try {
            fill(job, stopping, progress);
        } catch (CancellationException e) {
            LOG.info("backfill_interrupted: {} will begin again after the restart", job.name());
            return;
        } catch (BacktestException e) {
            failure = e.getMessage();
        } catch (IOException | RuntimeException e) {
            LOG.error("backfill_failed: {}", job.name(), e);
            failure = "Something went wrong in Prahari. The log has the details.";
        }
        String why = failure;
        BacktestWorker.save(stopping, () -> {
            if (why == null) {
                store.succeeded(job.id(), progress.records, progress.keys);
            } else {
                store.failed(job.id(), why);
            }
            return true;
        });
        long nanos = System.nanoTime() - started;
        durations.get(why == null ? "success" : "failed").record(nanos, TimeUnit.NANOSECONDS);
        LOG.atInfo()
                .addKeyValue("jobId", job.name())
                .addKeyValue("result", why == null ? "success" : "failed")
                .addKeyValue("seconds", nanos / 1e9)
                .addKeyValue("records", progress.records)
                .addKeyValue("keys", progress.keys)
                .log(
                        "backfill_finished: {} {} after {} s, {} records read, {} keys filled",
                        job.name(),
                        why == null ? "succeeded" : "failed: " + why,
                        "%.1f".formatted(nanos / 1e9),
                        progress.records,
                        progress.keys);
    }

    private void fill(BackfillJob job, BooleanSupplier stopping, Progress progress) throws IOException {
        List<Instant> keptSince = keptSince(job);
        Instant settled =
                keptSince.stream().max(Comparator.naturalOrder()).orElseThrow().plus(SETTLED);
        Instant latest = Instant.now().plus(SETTLED); // the clock of the database may be ahead
        while (Instant.now().isBefore(settled) && Instant.now().isBefore(latest)) {
            checkStopping(stopping);
            checkStillKept(job, keptSince);
            Throttle.pause(WAIT_MILLIS);
        }
        DecisionEngine engine = host.engine();
        long windowMicros = job.counters().stream()
                .mapToLong(counter -> counter.window().lengthMicros())
                .max()
                .orElseThrow();
        long fromMicros = engine.nowMicros() - windowMicros - CounterBackfill.HORIZON_MICROS;
        CounterBackfill backfill =
                new CounterBackfill(new RuleSetHistory(publisher.published()), job.counters(), engine::payeeKeys);
        throttle.begin();
        host.holdJournalFrom(fromMicros);
        try {
            new JournalReader(host.journalDir()).readRange(fromMicros, Long.MAX_VALUE, new JournalReader.Visitor() {
                @Override
                public void olderFilesSkipped() {
                    backfill.olderFilesSkipped();
                }

                @Override
                public void segment(String file, long bootId, int shardCount) {
                    backfill.segment(file, bootId, shardCount);
                }

                @Override
                public void decision(JournaledDecision decision) {
                    other(decision);
                }

                @Override
                public void other(JournaledEvent event) {
                    backfill.other(event);
                    if (++progress.records % CHECK_EVERY == 0) {
                        checkStopping(stopping);
                        if (backfill.memoryBytes() > MAX_BYTES) {
                            throw new BacktestException("There are too many different users, devices or payees to"
                                    + " fill the counters. Wait until their windows have passed.");
                        }
                        throttle.pace();
                    }
                }
            });
        } finally {
            host.holdJournalFrom(Long.MAX_VALUE);
        }
        backfill.finish();
        backfill.forEachMissing(missed -> {
            if (!engine.histories().apply(missed, stopping)) {
                checkStopping(stopping);
                throw new BacktestException("A shard has died. Prahari needs a restart.");
            }
            progress.keys++;
            throttle.pace();
        });
        while (!host.historiesAreOnDisk()) {
            checkStopping(stopping);
            Throttle.pause(WAIT_MILLIS);
        }
        checkStillKept(job, keptSince);
    }

    private void checkStillKept(BackfillJob job, List<Instant> before) {
        if (!keptSince(job).equals(before)) {
            throw new BacktestException("Other rule sets were published meanwhile, and the counters started again."
                    + " Start another backfill.");
        }
    }

    private List<Instant> keptSince(BackfillJob job) {
        List<Instant> all = new ArrayList<>();
        for (CounterSpec counter : job.counters()) {
            Instant since = publisher.keptSince(counter);
            if (since == null) {
                throw new BacktestException("The active rule set does not use " + counter + " any more.");
            }
            all.add(since);
        }
        return all;
    }

    private static void checkStopping(BooleanSupplier stopping) {
        if (stopping.getAsBoolean()) {
            throw new CancellationException();
        }
    }
}
