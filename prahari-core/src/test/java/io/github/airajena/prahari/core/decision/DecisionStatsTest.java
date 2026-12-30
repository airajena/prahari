package io.github.airajena.prahari.core.decision;

import static io.github.airajena.prahari.core.decision.Engines.PATIENT;
import static io.github.airajena.prahari.core.decision.Engines.addPayee;
import static io.github.airajena.prahari.core.decision.Engines.engine;
import static io.github.airajena.prahari.core.decision.Engines.live;
import static io.github.airajena.prahari.core.decision.Engines.payment;
import static io.github.airajena.prahari.core.decision.Engines.rule;
import static io.github.airajena.prahari.core.decision.Engines.rules;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.rule.Rollout;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

/** What the engine counts, for metrics. */
class DecisionStatsTest {

    private static final RuleSet RULES = rules(
            1,
            PATIENT,
            live("BIG", "txn.amount > 1000", RuleAction.BLOCK),
            live("HUGE", "txn.amount > 1000000", RuleAction.BLOCK),
            rule("MAYBE", Checkpoint.PAYMENT, "txn.amount > 500", RuleAction.REVIEW, RuleMode.SHADOW));

    private final Engines.ManualClock clock = new Engines.ManualClock();
    private final CountDownLatch release = new CountDownLatch(1);

    private static long decisions(DecisionStats stats) {
        long total = 0;
        for (Checkpoint checkpoint : Checkpoint.values()) {
            for (DecisionAction action : DecisionAction.values()) {
                total += stats.decisions(checkpoint, action);
            }
        }
        return total;
    }

    @Test
    void decisionsAndRuleMatches() {
        try (DecisionEngine engine = engine(RULES, clock)) {
            engine.start();
            DecisionStats stats = engine.stats();
            assertThat(stats.liveMatches()).as("known before the first match").isEqualTo(Map.of("BIG", 0L, "HUGE", 0L));
            assertThat(stats.shadowMatches()).isEqualTo(Map.of("MAYBE", 0L));

            engine.decide(payment("r1", "U1", "P1", 100));
            engine.decide(payment("r2", "U1", "P1", 60_000));
            engine.decide(payment("r3", "U1", "P1", 200_000));
            engine.decide(addPayee("r4", "U1", "P1"));

            assertThat(stats.decisions(Checkpoint.PAYMENT, DecisionAction.ALLOW))
                    .isEqualTo(2);
            assertThat(stats.decisions(Checkpoint.PAYMENT, DecisionAction.BLOCK))
                    .isEqualTo(1);
            assertThat(stats.decisions(Checkpoint.ADD_PAYEE, DecisionAction.ALLOW))
                    .isEqualTo(1);
            assertThat(decisions(stats)).isEqualTo(4);
            assertThat(stats.liveMatches()).isEqualTo(Map.of("BIG", 1L, "HUGE", 0L));
            assertThat(stats.shadowMatches()).isEqualTo(Map.of("MAYBE", 2L));
            assertThat(stats.ruleErrors()).isEqualTo(Map.of("BIG", 0L, "HUGE", 0L, "MAYBE", 0L));
            assertThat(stats.userProfileMisses()).isEqualTo(4);
            assertThat(LongStream.of(stats.latencyNanos(Checkpoint.PAYMENT).counts())
                            .sum())
                    .isEqualTo(3);
            assertThat(stats.latencyNanos(Checkpoint.ADD_PAYEE).sum()).isPositive();
        }
    }

    @Test
    void aRuleThatGoesLiveIsCountedAnewAndKeepsItsShadowMatches() {
        try (DecisionEngine engine = engine(RULES, clock)) {
            engine.start();
            engine.decide(payment("r1", "U1", "P1", 60_000));
            engine.publish(rules(2, PATIENT, live("MAYBE", "txn.amount > 500", RuleAction.REVIEW)));
            engine.decide(payment("r2", "U1", "P1", 60_000));
            assertThat(engine.stats().shadowMatches()).isEqualTo(Map.of("MAYBE", 1L));
            assertThat(engine.stats().liveMatches()).isEqualTo(Map.of("BIG", 0L, "HUGE", 0L, "MAYBE", 1L));
        }
    }

    @Test
    void aRuleThatIsLiveForSomeIsKnownInBothFromTheStart() {
        RuleSet some = rules(
                1, PATIENT, live("SOME", "txn.amount > 500", RuleAction.REVIEW).with(new Rollout(10, null)));
        try (DecisionEngine engine = engine(some, clock)) {
            engine.start();
            assertThat(engine.stats().liveMatches()).isEqualTo(Map.of("SOME", 0L));
            assertThat(engine.stats().shadowMatches()).isEqualTo(Map.of("SOME", 0L));

            for (int i = 0; i < 100; i++) {
                engine.decide(payment("r" + i, "U" + i, "P1", 60_000));
            }
            long live = engine.stats().liveMatches().get("SOME");
            assertThat(live).isBetween(1L, 30L);
            assertThat(engine.stats().shadowMatches()).isEqualTo(Map.of("SOME", 100 - live));
        }
    }

    @Test
    void aRepeatIsNoSecondDecision() {
        try (DecisionEngine engine = engine(RULES, clock)) {
            engine.start();
            engine.decide(payment("r1", "U1", "P1", 200_000));
            engine.decide(payment("r1", "U1", "P1", 200_000));
            assertThat(decisions(engine.stats())).isEqualTo(1);
            assertThat(engine.stats().liveMatches()).containsEntry("BIG", 1L);
            assertThat(engine.stats().repeatsAnswered()).isEqualTo(1);
            assertThat(engine.stats().repeatsWaiting()).isZero();
            assertThat(engine.idempotencyEntries()).isEqualTo(1);
        }
    }

    @Test
    void fallbacksAndLateReplies() throws Exception {
        FaultHooks stall = new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        RuleSetConfig config = new RuleSetConfig(Duration.ofMillis(300), 200_000);
        RuleSet rules = rules(1, config, live("OFTEN", "count(user, 1h) >= 0", RuleAction.BLOCK));
        // Closed before the engine, which waits for its shards, even if a check fails.
        try (DecisionEngine engine = engine(rules, clock, 64, 64, stall);
                AutoCloseable _ = release::countDown;
                ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            engine.start();
            DecisionStats stats = engine.stats();
            Future<Decision> first = callers.submit(() -> engine.decide(payment("r1", "U1", "P1", 100)));
            while (engine.idempotencyEntries() == 0) {
                Thread.onSpinWait();
            }
            Decision repeated = engine.decide(payment("r1", "U1", "P1", 100));
            assertThat(first.get().fallback()).isEqualTo(Fallback.FALLBACK_TIMEOUT);
            assertThat(repeated.idempotentReplay()).isTrue();
            assertThat(stats.repeatsWaiting()).isEqualTo(1);
            assertThat(stats.fallbacks(Checkpoint.PAYMENT, Fallback.FALLBACK_TIMEOUT))
                    .isEqualTo(1);
            assertThat(stats.fallbacks(Checkpoint.PAYMENT, Fallback.FALLBACK_OVERLOAD))
                    .isZero();
            assertThat(decisions(stats)).isEqualTo(1);
            assertThat(stats.liveMatches()).as("no rule decided").isEqualTo(Map.of("OFTEN", 0L));
            assertThat(lateReplies(engine)).containsExactlyInAnyOrder(0L, 0L, 0L, 1L);
        }
    }

    private static List<Long> lateReplies(DecisionEngine engine) {
        return IntStream.range(0, engine.shards().size())
                .mapToObj(i -> engine.shards().shard(i).stats().lateReplies())
                .toList();
    }
}
