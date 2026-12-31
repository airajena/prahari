package io.github.airajena.prahari.core.journal;

import static io.github.airajena.prahari.core.decision.Engines.live;
import static io.github.airajena.prahari.core.decision.Engines.payment;
import static io.github.airajena.prahari.core.decision.Engines.rules;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.replay.Recovery;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

/**
 * The process {@link JournalCrashTest} kills. Recovers from the journal, then decides about 2,000 requests per second, journals them,
 * and prints one line per answer: request ID and the time of the answer.
 */
final class CrashChild {

    private CrashChild() {}

    static final RuleSet RULES = rules(
            1,
            new RuleSetConfig(Duration.ofMillis(20), 200_000),
            live("BUSY", "count(user, 1h) >= 50", RuleAction.CHALLENGE),
            live("PAYERS", "distinct_payers(payee, 24h) >= 500", RuleAction.CHALLENGE));

    /** Like the server does before it opens its port. */
    private static void warmUp(EngineConfig config) throws IOException {
        Path dir = Files.createTempDirectory("prahari-warm-up");
        DecisionEngine engine =
                Recovery.run(dir, RuleSetHistory.of(RULES)).engine(config, RULES, ProfileSet.EMPTY, FaultHooks.NONE);
        JournalWriter journal = new JournalWriter(engine.journal(), JournalConfig.in(dir), 4, 0, JournalListener.NONE);
        engine.start();
        journal.start(engine.nowMicros());
        for (int i = 0; i < 2_000; i++) {
            engine.decide(payment("W" + i, "U" + i % 100, "P1", 100));
        }
        engine.close();
        journal.close();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                Files.delete(file);
            }
        }
        Files.delete(dir);
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        EngineConfig config = new EngineConfig(4, QueueType.DEFAULT, 4_096, 65_536);
        DecisionEngine engine =
                Recovery.run(dir, RuleSetHistory.of(RULES)).engine(config, RULES, ProfileSet.EMPTY, FaultHooks.NONE);
        warmUp(config);
        long bootId = ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now());
        engine.start();
        new JournalWriter(engine.journal(), JournalConfig.in(dir), 4, bootId, JournalListener.NONE)
                .start(engine.nowMicros());
        for (int i = 0; ; i++) {
            if (i % 4 == 0) {
                LockSupport.parkNanos(1_000_000);
            }
            String id = bootId + "-" + i;
            Thread.ofVirtual().start(() -> {
                engine.decide(payment(id, "U" + id.hashCode() % 100, "P1", 100));
                String line = id + " " + ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now()) + "\n";
                synchronized (System.out) {
                    System.out.print(line);
                    System.out.flush();
                }
            });
        }
    }
}
