package io.github.airajena.prahari.server;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.journal.DataDir;
import io.github.airajena.prahari.core.journal.JournalConfig;
import io.github.airajena.prahari.core.journal.JournalListener;
import io.github.airajena.prahari.core.journal.JournalWriter;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.replay.Recovery;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.server.web.ApiException;
import io.github.airajena.prahari.server.web.ErrorCode;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Owns the engine, its journal and the data directory, from recovery to shutdown. */
@Component
public class EngineHost {

    private static final Logger LOG = LoggerFactory.getLogger(EngineHost.class);

    private record Running(DecisionEngine engine, JournalWriter journal, Duration recoveryTook) {}

    private final Path dataPath;
    private final FaultHooks hooks;
    private DataDir dataDir;
    private volatile int recoveryPercent;
    private volatile Running running;

    /** @param hooks only tests have one */
    EngineHost(@Value("${prahari.data-dir}") Path dataPath, ObjectProvider<FaultHooks> hooks) {
        this.dataPath = dataPath;
        this.hooks = hooks.getIfAvailable(() -> FaultHooks.NONE);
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
     * Rebuilds the counters from the journal and starts deciding (FR-44).
     *
     * @param published every rule set the journal may refer to, the current one last
     */
    synchronized void start(List<RuleSet> published, ProfileSet profiles) throws IOException {
        dataDir = DataDir.open(dataPath);
        Recovery recovery =
                Recovery.run(dataDir.journal(), new RuleSetHistory(published), percent -> recoveryPercent = percent);
        Recovery.Report report = recovery.report();
        LOG.info(
                "recovery_done: {} decisions and {} remembered answers in {} ms, {} gaps, {} damaged places,"
                        + " {} decisions with an unknown rule set",
                report.decisions(),
                report.answersRemembered(),
                report.took().toMillis(),
                report.gaps().size(),
                report.damage().size(),
                report.unknownRuleSets());

        EngineConfig config = EngineConfig.defaults();
        DecisionEngine engine = recovery.engine(config, published.getLast(), profiles, hooks);
        long bootId = TimeUnit.MILLISECONDS.toMicros(System.currentTimeMillis());
        JournalWriter journal = new JournalWriter(
                engine.journal(), JournalConfig.in(dataDir.journal()), config.shardCount(), bootId, new JournalLog());
        engine.start();
        journal.start();
        running = new Running(engine, journal, report.took());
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

    public Path journalDir() {
        return dataDir.journal();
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
                last.engine().close();
                last.journal().close();
            }
        } finally {
            if (dataDir != null) {
                dataDir.close();
            }
        }
    }

    private static final class JournalLog implements JournalListener {

        @Override
        public void writeFailed(IOException error) {
            // The writer tries again after a second, so this cannot flood the log.
            LOG.error("journal_write_failed: {}", error.toString());
        }

        @Override
        public void segmentDeleted(String fileName) {
            LOG.info("journal_segment_deleted: {}", fileName);
        }
    }
}
