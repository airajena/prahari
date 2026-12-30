package io.github.airajena.prahari.server.backtest;

import io.github.airajena.prahari.core.backtest.Backtest;
import io.github.airajena.prahari.core.backtest.BacktestException;
import io.github.airajena.prahari.core.backtest.BacktestResult;
import io.github.airajena.prahari.core.backtest.Labels;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.core.rule.RuleSetException;
import io.github.airajena.prahari.server.EngineHost;
import io.github.airajena.prahari.server.backtest.BacktestJob.Candidate;
import io.github.airajena.prahari.server.profiles.ProfileReloader;
import io.github.airajena.prahari.server.rules.Publisher;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs the back-tests and backfills, one at a time, on one thread of the lowest priority (FR-43). It shares only
 * the processor, memory and disk with live decisions, and {@link Throttle} keeps its share small.
 */
@Component
public class BacktestWorker {

    private static final Logger LOG = LoggerFactory.getLogger(BacktestWorker.class);

    /** Most memory for the counters and labels of a job (FM-BT-2). */
    private static final long MAX_BYTES = 300L << 20;

    /** The longest window a counter can have, so nothing before it is ever read. */
    private static final Duration WARM_UP = Duration.ofHours(24);

    /**
     * How long after its receive time a decision may still be missing from the journal: the time limit, the
     * answer of a slow shard and the wait for the next sync.
     */
    private static final Duration JOURNAL_DELAY = Duration.ofSeconds(1);

    private static final long REPORT_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long RETRY_MILLIS = 5_000;

    private final BacktestStore store;
    private final BackfillStore backfills;
    private final BackfillRunner backfillRunner;
    private final Throttle throttle;
    private final EngineHost host;
    private final Publisher publisher;
    private final ProfileReloader profiles;
    private final Path labelsDir;

    private final Map<String, Timer> durations = new HashMap<>();
    private final Counter recordsRead;
    private volatile boolean running;
    private volatile int waiting;

    private final Semaphore wake = new Semaphore(0);
    private volatile boolean stopping;
    private Thread thread;

    BacktestWorker(
            BacktestStore store,
            BackfillStore backfills,
            BackfillRunner backfillRunner,
            Throttle throttle,
            EngineHost host,
            Publisher publisher,
            ProfileReloader profiles,
            @Value("${prahari.labels-dir}") Path labelsDir,
            MeterRegistry metrics) {
        this.store = store;
        this.backfills = backfills;
        this.backfillRunner = backfillRunner;
        this.throttle = throttle;
        this.host = host;
        this.publisher = publisher;
        this.profiles = profiles;
        this.labelsDir = labelsDir;
        for (String result : List.of("success", "failed", "cancelled")) {
            durations.put(
                    result,
                    Timer.builder("prahari.backtest.duration")
                            .tag("result", result)
                            .serviceLevelObjectives(IntStream.of(1, 5, 15, 30, 60, 300, 900, 3_600)
                                    .mapToObj(Duration::ofSeconds)
                                    .toArray(Duration[]::new))
                            .register(metrics));
        }
        this.recordsRead = metrics.counter("prahari.backtest.records.replayed");
        Gauge.builder("prahari.backtest.jobs", () -> running ? 1 : 0)
                .tag("state", "running")
                .register(metrics);
        Gauge.builder("prahari.backtest.jobs", () -> waiting)
                .tag("state", "queued")
                .register(metrics);
    }

    /** In the background, so that asking for the metrics never waits for Postgres. */
    @Scheduled(fixedDelayString = "${prahari.postgres-check-interval}")
    void countWaiting() {
        try {
            waiting = store.waiting();
        } catch (RuntimeException e) {
            // PostgresWatch reports this. The last number stays.
        }
    }

    /** Call once, when the engine runs. Goes on with the jobs that waited before the restart. */
    public synchronized void start() {
        int interrupted = store.failInterrupted();
        if (interrupted > 0) {
            LOG.warn("backtest_interrupted: {} job(s) by the last restart", interrupted);
        }
        int repeated = backfills.repeatInterrupted();
        if (repeated > 0) {
            LOG.info("backfill_repeated: {} job(s) that the last restart interrupted", repeated);
        }
        thread = Thread.ofPlatform()
                .name("prahari-backtest")
                .daemon(true)
                .priority(Thread.MIN_PRIORITY)
                .start(this::loop);
    }

    /** A job was added. */
    void wake() {
        wake.release();
    }

    /** A job that runs now stays RUNNING, and the next start marks it as interrupted. */
    @PreDestroy
    synchronized void stop() throws InterruptedException {
        stopping = true;
        wake.release();
        if (thread != null) {
            thread.join(Duration.ofSeconds(10));
        }
    }

    private void loop() {
        while (!stopping) {
            try {
                // A backfill is short, and somebody waits for it to make a rule live.
                Optional<BackfillJob> backfill = backfills.startNext();
                Optional<BacktestJob> next = backfill.isPresent() ? Optional.empty() : store.startNext();
                if (backfill.isPresent()) {
                    backfillRunner.run(backfill.get(), () -> stopping);
                } else if (next.isPresent()) {
                    run(next.get());
                } else {
                    wake.acquireUninterruptibly();
                    wake.drainPermits();
                }
            } catch (RuntimeException e) {
                LOG.warn("backtest_queue_unavailable: trying again in 5 s: {}", e.toString());
                Throttle.pause(RETRY_MILLIS);
            }
        }
    }

    private void run(BacktestJob job) {
        long started = System.nanoTime();
        long[] read = new long[1];
        LOG.atInfo()
                .addKeyValue("jobId", job.name())
                .addKeyValue("actor", job.requestedBy())
                .log(
                        "backtest_started: {}, {} to {}, {} rules, by {}",
                        job.name(),
                        job.from(),
                        job.to(),
                        job.rules().size(),
                        job.requestedBy());
        running = true;
        String result;
        String outcome;
        try {
            BacktestResult found = test(job, read);
            result = save(() -> stopping, () -> store.succeeded(job.id(), read[0], found)) ? "success" : "cancelled";
            outcome = result.equals("success") ? "succeeded" : result;
        } catch (CancellationException e) {
            result = stopping ? "interrupted" : "cancelled";
            outcome = result;
        } catch (BacktestException e) {
            result = fail(job, e.getMessage()) ? "failed" : "cancelled";
            outcome = result.equals("failed") ? "failed: " + e.getMessage() : result;
        } catch (IOException | RuntimeException e) {
            LOG.error("backtest_failed: {}", job.name(), e);
            result = fail(job, "Something went wrong in Prahari. The log has the details.") ? "failed" : "cancelled";
            outcome = result;
        }
        running = false;
        long nanos = System.nanoTime() - started;
        double seconds = nanos / 1e9;
        if (!result.equals("interrupted")) {
            durations.get(result).record(nanos, TimeUnit.NANOSECONDS);
        }
        LOG.atInfo()
                .addKeyValue("jobId", job.name())
                .addKeyValue("result", result)
                .addKeyValue("seconds", seconds)
                .addKeyValue("records", read[0])
                .log(
                        "backtest_finished: {} {} after {} s, {} records read, {} per second",
                        job.name(),
                        outcome,
                        "%.1f".formatted(seconds),
                        read[0],
                        (long) (read[0] / seconds));
    }

    /** Returns {@code false} if the job was cancelled. */
    private boolean fail(BacktestJob job, String why) {
        return save(() -> stopping, () -> store.failed(job.id(), why));
    }

    /** A database that is away for a while must not cost the result of a long job. */
    static boolean save(BooleanSupplier stopping, BooleanSupplier write) {
        while (true) {
            try {
                return write.getAsBoolean();
            } catch (RuntimeException e) {
                if (stopping.getAsBoolean()) {
                    throw e;
                }
                LOG.warn("backtest_not_saved: trying again in 5 s: {}", e.toString());
                Throttle.pause(RETRY_MILLIS);
            }
        }
    }

    private BacktestResult test(BacktestJob job, long[] read) throws IOException {
        Duration untilJournaled = Duration.between(Instant.now(), job.to().plus(JOURNAL_DELAY));
        if (untilJournaled.isPositive()) {
            Throttle.pause(untilJournaled.toMillis() + 1);
        }
        if (stopping || !report(job.id(), 0, 0)) {
            throw new CancellationException();
        }
        host.holdJournalFrom(ChronoUnit.MICROS.between(Instant.EPOCH, job.from().minus(WARM_UP)));
        try {
            Labels labels = job.labelsFile() == null ? null : LabelFiles.read(labelsDir, job.labelsFile(), MAX_BYTES);
            var request = new Backtest.Request(
                    host.journalDir(),
                    job.from(),
                    job.to(),
                    Backtest.candidates(
                            job.rules().stream().map(Candidate::definition).toList()),
                    job.onlyRecordedFacts(),
                    new RuleSetHistory(publisher.published()),
                    profiles::find,
                    host.engine().blocklist(),
                    labels,
                    MAX_BYTES);
            long[] reported = {System.nanoTime()};
            throttle.begin();
            return Backtest.run(request, (records, percent) -> {
                recordsRead.increment(records - read[0]);
                read[0] = records;
                if (stopping) {
                    throw new CancellationException();
                }
                if (System.nanoTime() - reported[0] > REPORT_NANOS) {
                    reported[0] = System.nanoTime();
                    if (!report(job.id(), records, percent)) {
                        throw new CancellationException();
                    }
                }
                throttle.pace();
            });
        } catch (RuleSetException e) {
            throw new BacktestException("The rules do not compile together any more: " + e.getMessage());
        } finally {
            host.holdJournalFrom(Long.MAX_VALUE);
        }
    }

    /** Returns {@code false} if the job was cancelled. */
    private boolean report(long id, long records, int percent) {
        try {
            return store.progress(id, records, percent);
        } catch (RuntimeException e) {
            LOG.warn("backtest_progress_not_saved: {}", e.toString());
            return true;
        }
    }
}
