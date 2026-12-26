package io.github.airajena.prahari.bench;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.PendingDecision;
import io.github.airajena.prahari.core.decision.Sequencer;
import io.github.airajena.prahari.core.journal.JournalConfig;
import io.github.airajena.prahari.core.journal.JournalListener;
import io.github.airajena.prahari.core.journal.JournalWriter;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.replay.Recovery;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.sim.SampleTraffic;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

/**
 * How long a restart takes: writes a journal of 5 million decisions spread over 24 hours, then recovers
 * from it (NFR-8: under 60 s).
 *
 * <p>Run with {@code ./gradlew :prahari-bench:recoveryBenchmark}, or give another number of decisions as
 * argument. Needs about 1.3 GB in the temporary directory, which it deletes afterwards. With a directory as
 * second argument it keeps the journal there and uses it again next time.
 *
 * <p>The journal was just written, so the operating system probably still has it in memory: a cold start
 * also has to read it from disk.
 */
public final class RecoveryBenchmark {

    private static final int BATCH = 100_000;

    private RecoveryBenchmark() {}

    public static void main(String[] args) throws Exception {
        int decisions = args.length > 0 ? Integer.parseInt(args[0]) : 5_000_000;
        boolean keep = args.length > 1;
        Path dir =
                keep ? Files.createDirectories(Path.of(args[1])) : Files.createTempDirectory("prahari-recovery-bench");
        try {
            EngineConfig config = new EngineConfig(6, QueueType.DEFAULT, 1_024, 65_536);
            if (isEmpty(dir)) {
                writeAndReport(dir, config, decisions);
            }
            long from = System.nanoTime();
            Recovery recovery = Recovery.run(dir, RuleSetHistory.of(SampleTraffic.rules()));
            DecisionEngine engine =
                    recovery.engine(config, SampleTraffic.rules(), SampleTraffic.profiles(), FaultHooks.NONE);
            engine.start();
            double seconds = (System.nanoTime() - from) / 1e9;
            engine.close();
            Recovery.Report report = recovery.report();
            System.out.printf(
                    "recovered %,d decisions in %.1f s (%,.0f per second), %,d answers remembered, %d gaps%n",
                    report.decisions(),
                    seconds,
                    report.decisions() / seconds,
                    report.answersRemembered(),
                    report.gaps().size());
        } finally {
            if (!keep) {
                try (Stream<Path> files = Files.list(dir)) {
                    for (Path file : files.toList()) {
                        Files.delete(file);
                    }
                }
                Files.delete(dir);
            }
        }
    }

    private static boolean isEmpty(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.findAny().isEmpty();
        }
    }

    private static void writeAndReport(Path dir, EngineConfig config, int decisions) throws IOException {
        long from = System.nanoTime();
        write(dir, config, decisions);
        long bytes = 0;
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                bytes += Files.size(file);
            }
        }
        System.out.printf(
                "wrote %,d decisions over 24 h, %,d MB, in %.1f s%n",
                decisions, bytes >> 20, (System.nanoTime() - from) / 1e9);
    }

    /** Runs the engine on this thread, with a clock that covers 24 hours in a minute or so. */
    private static void write(Path dir, EngineConfig config, int decisions) throws IOException {
        long gapMicros = Duration.ofHours(24).toNanos() / 1_000 / decisions;
        AtomicLong clock = new AtomicLong(1_766_000_000_000_000L);
        RuleSet rules = SampleTraffic.rules();
        DecisionEngine engine = new DecisionEngine(
                config, rules, SampleTraffic.profiles(), new Sequencer(clock::get, 0), FaultHooks.NONE);
        try (JournalWriter writer = new JournalWriter(
                engine.journal(), JournalConfig.in(dir), config.shardCount(), 1, JournalListener.NONE)) {
            writer.start();
            Random random = new Random(7);
            for (int done = 0; done < decisions; done += BATCH) {
                for (DecisionRequest request :
                        SampleTraffic.traffic(random, "b" + done, Math.min(BATCH, decisions - done))) {
                    clock.addAndGet(gapMicros);
                    decide(engine, request);
                }
            }
        }
    }

    private static void decide(DecisionEngine engine, DecisionRequest request) {
        PendingDecision pending = engine.begin(request);
        while (!pending.reserve()) {
            LockSupport.parkNanos(100_000); // the journal is catching up
        }
        pending.scatter();
        for (int i = 0; i < engine.shards().size(); i++) {
            while (engine.shards().shard(i).step()) {
                // until this shard has answered
            }
        }
        pending.gather(System.nanoTime());
        pending.decide();
        pending.record();
    }
}
