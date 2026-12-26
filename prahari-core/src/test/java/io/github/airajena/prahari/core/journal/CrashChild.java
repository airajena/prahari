package io.github.airajena.prahari.core.journal;

import static io.github.airajena.prahari.core.decision.Engines.live;
import static io.github.airajena.prahari.core.decision.Engines.payment;
import static io.github.airajena.prahari.core.decision.Engines.rules;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.Engines;
import io.github.airajena.prahari.core.decision.MonotonicClock;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * The process {@link JournalCrashTest} kills. Decides about 2,000 requests per second, journals them,
 * and prints one line per answer: request ID and the time of the answer.
 */
final class CrashChild {

    private CrashChild() {}

    public static void main(String[] args) throws Exception {
        MonotonicClock clock = new MonotonicClock(0);
        long bootId = clock.nowMicros();
        DecisionEngine engine = Engines.engine(
                rules(
                        1,
                        new RuleSetConfig(Duration.ofMillis(20), 200_000),
                        live("BUSY", "count(user, 1h) >= 50", RuleAction.CHALLENGE)),
                clock,
                4_096,
                65_536,
                FaultHooks.NONE);
        engine.start();
        new JournalWriter(engine.journal(), JournalConfig.in(Path.of(args[0])), 4, bootId, JournalListener.NONE)
                .start();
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
