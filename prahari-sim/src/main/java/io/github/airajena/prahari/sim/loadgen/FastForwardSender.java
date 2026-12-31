package io.github.airajena.prahari.sim.loadgen;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.PendingDecision;
import io.github.airajena.prahari.core.decision.Sequencer;
import io.github.airajena.prahari.core.journal.JournalConfig;
import io.github.airajena.prahari.core.journal.JournalListener;
import io.github.airajena.prahari.core.journal.JournalWriter;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.shard.Shard;
import io.github.airajena.prahari.core.snapshot.SnapshotListener;
import io.github.airajena.prahari.core.snapshot.SnapshotWriter;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.LockSupport;

/**
 * Runs the engine on the calling thread with a clock that jumps to each request's time, so a day passes
 * in seconds. There are no races and no deadlines, so the same requests always get the same decisions
 * (10 §3). Only the journal writer has a thread of its own.
 */
public final class FastForwardSender implements Sender {

    private final long startMicros;
    private final DecisionEngine engine;
    private final JournalWriter journal;
    private final SnapshotWriter snapshots;
    private long nowMicros;

    /** @param start the time on the engine's clock when the run begins */
    public FastForwardSender(EngineConfig config, RuleSet rules, ProfileSet profiles, Instant start, Path journalDir)
            throws IOException {
        this.startMicros = ChronoUnit.MICROS.between(Instant.EPOCH, start);
        this.nowMicros = startMicros;
        this.engine = new DecisionEngine(config, rules, profiles, new Sequencer(() -> nowMicros, 0), FaultHooks.NONE);
        this.journal = new JournalWriter(
                engine.journal(), JournalConfig.in(journalDir), config.shardCount(), startMicros, JournalListener.NONE);
        this.snapshots = new SnapshotWriter(
                engine.shards(),
                journalDir.resolve("snapshots"),
                Duration.ofDays(1),
                startMicros,
                SnapshotListener.NONE);
        journal.start(startMicros);
    }

    /** Writes a snapshot of every shard as it is now into the folder {@code snapshots} of the journal. */
    public void takeSnapshots() {
        Thread writer = Thread.ofPlatform().start(snapshots::takeAll);
        while (writer.isAlive()) {
            stepShards();
        }
    }

    private void stepShards() {
        for (int i = 0; i < engine.shards().size(); i++) {
            Shard shard = engine.shards().shard(i);
            while (shard.step()) {
                // until this shard has nothing more to do
            }
        }
    }

    @Override
    public CompletableFuture<Answer> send(long offsetMicros, DecisionRequest request) {
        nowMicros = startMicros + offsetMicros;
        PendingDecision pending = engine.begin(request);
        while (!pending.reserve()) {
            if (journal.failure() != null) {
                throw new IllegalStateException("the journal stopped", journal.failure());
            }
            LockSupport.parkNanos(100_000); // the journal is catching up
        }
        pending.scatter();
        stepShards();
        pending.gather(System.nanoTime());
        Decision decision = pending.decide();
        pending.record();
        return CompletableFuture.completedFuture(Answer.of(decision));
    }

    @Override
    public void close() throws IOException {
        engine.close();
        journal.close();
    }
}
