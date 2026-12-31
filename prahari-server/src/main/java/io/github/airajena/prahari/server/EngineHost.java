package io.github.airajena.prahari.server;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.journal.DataDir;
import io.github.airajena.prahari.core.journal.JournalConfig;
import io.github.airajena.prahari.core.journal.JournalWriter;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.replay.Recovery;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.snapshot.SnapshotWriter;
import io.github.airajena.prahari.server.web.ApiException;
import io.github.airajena.prahari.server.web.ErrorCode;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Owns the engine, its journal and the data directory, from recovery to shutdown. */
@Component
public class EngineHost {

    private record Running(
            DecisionEngine engine, JournalWriter journal, SnapshotWriter snapshots, Duration recoveryTook) {}

    private final Path dataPath;
    private final FaultHooks hooks;
    private final MeterRegistry metrics;
    private final StartupReport startup;
    private final Duration snapshotInterval;
    private final Set<String> splitPayees;
    private DataDir dataDir;
    private volatile int recoveryPercent;
    private volatile Running running;

    /** @param hooks only tests have one */
    EngineHost(
            @Value("${prahari.data-dir}") Path dataPath,
            ObjectProvider<FaultHooks> hooks,
            MeterRegistry metrics,
            StartupReport startup,
            @Value("${prahari.snapshot-interval}") Duration snapshotInterval,
            @Value("${prahari.split-payees}") Set<String> splitPayees) {
        this.dataPath = dataPath;
        this.hooks = hooks.getIfAvailable(() -> FaultHooks.NONE);
        this.metrics = metrics;
        this.startup = startup;
        this.snapshotInterval = snapshotInterval;
        this.splitPayees = Set.copyOf(splitPayees);
    }

    /** Whether an earlier run left a journal. */
    boolean hasJournal() throws IOException {
        Path journal = dataPath.resolve("journal");
        if (!Files.isDirectory(journal)) {
            return false;
        }
        try (Stream<Path> files = Files.list(journal)) {
            return files.findAny().isPresent();
        }
    }

    /**
     * Rebuilds the counters from snapshots and the journal and starts deciding (FR-44).
     *
     * @param published every rule set the journal may refer to, the current one last
     */
    synchronized void start(List<RuleSet> published, ProfileSet profiles) throws IOException {
        dataDir = DataDir.open(dataPath);
        Recovery recovery = Recovery.run(
                dataDir.journal(),
                dataDir.snapshots(),
                new RuleSetHistory(published),
                percent -> recoveryPercent = percent);
        Recovery.Report report = recovery.report();
        startup.journalRead(report);
        startup.phaseDone("replay", report.took().toNanos());

        long from = System.nanoTime();
        EngineConfig config = EngineConfig.defaults().withSplitPayees(splitPayees);
        DecisionEngine engine = recovery.engine(config, published.getLast(), profiles, hooks);
        startup.phaseDone("idempotency", System.nanoTime() - from);
        long bootId = TimeUnit.MILLISECONDS.toMicros(System.currentTimeMillis());
        JournalWriter journal = new JournalWriter(
                engine.journal(),
                JournalConfig.in(dataDir.journal()),
                config.shardCount(),
                bootId,
                new JournalMetrics(metrics));
        SnapshotWriter snapshots = new SnapshotWriter(
                engine.shards(),
                dataDir.snapshots(),
                snapshotInterval,
                bootId,
                new SnapshotMetrics(metrics, config.shardCount()));
        engine.start();
        journal.start(engine.nowMicros());
        snapshots.start();
        running = new Running(engine, journal, snapshots, report.took());
    }

    /**
     * The running engine.
     *
     * @throws ApiException {@code NOT_READY} while recovery is running
     */
    public DecisionEngine engine() {
        Running now = running;
        if (now == null) {
            throw new ApiException(ErrorCode.NOT_READY, "Prahari is still starting. See GET /api/v1/health.");
        }
        return now.engine();
    }

    /** Payees whose counters are spread over all shards. */
    Set<String> splitPayees() {
        return splitPayees;
    }

    public boolean isRunning() {
        return running != null;
    }

    public int recoveryPercent() {
        return recoveryPercent;
    }

    /** Only when running. */
    public Duration recoveryTook() {
        return running.recoveryTook();
    }

    /** Only when running. */
    public Duration journalLag() {
        return Duration.ofNanos(running.journal().lagNanos());
    }

    /** The newest outcomes that a crash cannot take away any more, per partition of the feed. */
    public Map<Integer, Long> outcomesOnDisk() {
        Running now = running;
        return now == null ? Map.of() : now.journal().outcomesOnDisk();
    }

    /** Whether a crash cannot take away any more what a backfill has added so far. */
    public boolean historiesAreOnDisk() {
        Running now = running;
        return now != null
                && now.journal().historiesOnDisk() >= now.engine().histories().added();
    }

    public Path journalDir() {
        return dataDir.journal();
    }

    /** A place for files that nobody needs after the start. */
    Path warmUpDir() {
        return dataPath.resolve("warm-up");
    }

    /** How long the journal is kept. */
    public Duration journalRetention() {
        return JournalConfig.in(dataDir.journal()).retention();
    }

    /** Keeps every journal file with decisions from this moment on. {@code Long.MAX_VALUE} ends that. */
    public void holdJournalFrom(long micros) {
        Running now = running;
        if (now != null) {
            now.journal().holdFrom(micros);
        }
    }

    /** Whether live requests are piling up in front of a shard, so that other work should wait. */
    public boolean isBusy() {
        Running now = running;
        if (now == null) {
            return false;
        }
        var shards = now.engine().shards();
        for (int i = 0; i < shards.size(); i++) {
            if (shards.shard(i).queueSize() * 4 > shards.shard(i).queueCapacity()) {
                return true;
            }
        }
        return false;
    }

    /** {@code false} if a shard or the journal thread has died of a bug. Only when running. */
    public boolean isHealthy() {
        return isHealthy(running);
    }

    private static boolean isHealthy(Running now) {
        var shards = now.engine().shards();
        for (int i = 0; i < shards.size(); i++) {
            if (!shards.shard(i).isAlive()) {
                return false;
            }
        }
        return now.journal().failure() == null;
    }

    /** Whether something died that should be running. {@code false} before the start and while stopping. */
    boolean hasDied() {
        Running now = running;
        return now != null && !isHealthy(now);
    }

    /** What killed a shard or the journal thread, or {@code null}. */
    Throwable failure() {
        Running now = running;
        if (now == null) {
            return null;
        }
        var shards = now.engine().shards();
        for (int i = 0; i < shards.size(); i++) {
            if (shards.shard(i).failure() != null) {
                return shards.shard(i).failure();
            }
        }
        return now.journal().failure();
    }

    @PreDestroy
    synchronized void stop() throws IOException {
        // The engine first: its last records still have to reach the journal.
        Running last = running;
        running = null;
        try {
            if (last != null) {
                last.snapshots().close();
                last.engine().close();
                last.journal().close();
            }
        } finally {
            if (dataDir != null) {
                dataDir.close();
            }
        }
    }
}
