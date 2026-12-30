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
 * Runs the back-tests, one at a time, on one thread of the lowest priority (FR-43). It shares only the
 * processor, memory and disk with live decisions. It rests most of the time, because even on another core
 * it slows them down, and it steps back whenever a live shard falls behind.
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
    private static final long BUSY_PAUSE_MILLIS = 50;
    private static final long RETRY_MILLIS = 5_000;

    /**
     * After this much work it rests {@link #REST_FACTOR} times as long. Without a rest, live p99 at 5,000
     * requests per second was a fifth higher (09 §7.2, entry 19).
     */
    private static final long WORK_NANOS = TimeUnit.MILLISECONDS.toNanos(5);

    private static final int REST_FACTOR = 3;

    private final BacktestStore store;
    private final EngineHost host;
    private final Publisher publisher;
    private final ProfileReloader profiles;
    private final Path labelsDir;

    private final Map<String, Timer> durations = new HashMap<>();
    private final Counter recordsRead;
    private final Counter restedSeconds;
    private volatile boolean running;
    private volatile int waiting;

    private final Semaphore wake = new Semaphore(0);
    private volatile boolean stopping;
    private Thread thread;

    BacktestWorker(
            BacktestStore store,
            EngineHost host,
            Publisher publisher,
            ProfileReloader profiles,
            @Value("${prahari.labels-dir}") Path labelsDir,
            MeterRegistry metrics) {
        this.store = store;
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
        this.restedSeconds = Counter.builder("prahari.backtest.throttled")
                .baseUnit("seconds")
                .register(metrics);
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
                Optional<BacktestJob> next = store.startNext();
                if (next.isPresent()) {
                    run(next.get());
                } else {
                    wake.acquireUninterruptibly();
                    wake.drainPermits();
                }
            } catch (RuntimeException e) {
                LOG.warn("backtest_queue_unavailable: trying again in 5 s: {}", e.toString());
                pause(RETRY_MILLIS);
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
            result = save(() -> store.succeeded(job.id(), read[0], found)) ? "success" : "cancelled";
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
        return save(() -> store.failed(job.id(), why));
    }

    /** A database that is away for a while must not cost the result of a long job. */
    private boolean save(BooleanSupplier write) {
        while (true) {
            try {
                return write.getAsBoolean();
            } catch (RuntimeException e) {
                if (stopping) {
                    throw e;
                }
                LOG.warn("backtest_not_saved: trying again in 5 s: {}", e.toString());
                pause(RETRY_MILLIS);
            }
        }
    }

    private BacktestResult test(BacktestJob job, long[] read) throws IOException {
        Duration untilJournaled = Duration.between(Instant.now(), job.to().plus(JOURNAL_DELAY));
        if (untilJournaled.isPositive()) {
            pause(untilJournaled.toMillis() + 1);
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
            long[] rested = {System.nanoTime()};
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
                long worked = System.nanoTime() - rested[0];
                if (host.isBusy()) {
                    rest(BUSY_PAUSE_MILLIS);
                    rested[0] = System.nanoTime();
                } else if (worked > WORK_NANOS) {
                    rest(TimeUnit.NANOSECONDS.toMillis(worked * REST_FACTOR));
                    rested[0] = System.nanoTime();
                }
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

    private void rest(long millis) {
        long from = System.nanoTime();
        pause(millis);
        restedSeconds.increment((System.nanoTime() - from) / 1e9);
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException("nobody interrupts this thread", e);
        }
    }
}
