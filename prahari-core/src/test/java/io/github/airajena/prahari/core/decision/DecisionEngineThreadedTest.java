package io.github.airajena.prahari.core.decision;

import static io.github.airajena.prahari.core.decision.Engines.PATIENT;
import static io.github.airajena.prahari.core.decision.Engines.drain;
import static io.github.airajena.prahari.core.decision.Engines.engine;
import static io.github.airajena.prahari.core.decision.Engines.live;
import static io.github.airajena.prahari.core.decision.Engines.payment;
import static io.github.airajena.prahari.core.decision.Engines.rule;
import static io.github.airajena.prahari.core.decision.Engines.rules;
import static io.github.airajena.prahari.core.rule.RuleAction.BLOCK;
import static io.github.airajena.prahari.core.rule.RuleAction.CHALLENGE;
import static io.github.airajena.prahari.core.rule.RuleAction.REVIEW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.counter.KeyHashing;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.profile.UserProfile;
import io.github.airajena.prahari.core.rule.Fact;
import io.github.airajena.prahari.core.rule.FeatureField;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The engine with real shard threads and many virtual threads calling it. */
@Timeout(120)
class DecisionEngineThreadedTest {

    private final Engines.ManualClock clock = new Engines.ManualClock();

    private static RuleSet userCounter(long version, RuleSetConfig config) {
        return rules(version, config, live("MANY_PAYMENTS", "count(user, 1h) >= 1000000", BLOCK));
    }

    /** Stalls one shard until released. */
    private static final class StalledShard implements FaultHooks {
        final int shard;
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        StalledShard(int shard) {
            this.shard = shard;
        }

        @Override
        public void beforeShardApply(int shardId) {
            if (shardId == shard) {
                reached.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static String userOnShard(int shard, int skip) {
        for (int i = 0; ; i++) {
            if (KeyHashing.shardOf(KeyHashing.user("U" + i), 4) == shard && skip-- == 0) {
                return "U" + i;
            }
        }
    }

    @Test
    void aStalledShardGivesATimeoutFallbackAndTheRecordFollowsLater() {
        StalledShard stall = new StalledShard(2);
        RuleSetConfig config = new RuleSetConfig(Duration.ofMillis(20), 200_000);
        try (DecisionEngine engine = engine(userCounter(1, config), clock, 64, 64, stall)) {
            engine.start();
            String slow = userOnShard(2, 0);

            long from = System.nanoTime();
            Decision d = engine.decide(payment("r1", slow, "P1", 300_000));
            long tookMillis = (System.nanoTime() - from) / 1_000_000;

            assertThat(d.fallback()).isEqualTo(Fallback.FALLBACK_TIMEOUT);
            assertThat(d.action()).isEqualTo(DecisionAction.REVIEW);
            // The strict limit + 1 ms check is a benchmark; shared CI machines are too noisy for it.
            assertThat(tookMillis).isBetween(19L, 500L);

            assertThat(engine.decide(payment("r2", userOnShard(1, 0), "P1", 100))
                            .fallback())
                    .as("other shards are unaffected")
                    .isIn(Fallback.NONE);
            assertThat(engine.journal().unfinished()).isEqualTo(1);

            stall.release.countDown();
        }
    }

    @Test
    void everyLateRecordArrivesOnceTheShardRecovers() {
        StalledShard stall = new StalledShard(0);
        RuleSetConfig config = new RuleSetConfig(Duration.ofMillis(1), 200_000);
        DecisionEngine engine = engine(userCounter(1, config), clock, 64, 64, stall);
        engine.start();
        for (int i = 0; i < 10; i++) {
            assertThat(engine.decide(payment("r" + i, userOnShard(0, i), "P1", 100))
                            .fallback())
                    .isEqualTo(Fallback.FALLBACK_TIMEOUT);
        }
        assertThat(drain(engine)).isEmpty();
        stall.release.countDown();
        engine.close();

        List<DecisionRecord> records = drain(engine);
        assertThat(records).hasSize(10);
        assertThat(records.stream().map(r -> r.shardTouches().getFirst().shardSeq()))
                .containsExactlyInAnyOrder(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);
    }

    @Test
    void aFullShardQueueAnswersWithoutWaiting() throws Exception {
        StalledShard stall = new StalledShard(3);
        try (DecisionEngine engine = engine(userCounter(1, PATIENT), clock, 4, 1_024, stall);
                ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            engine.start();
            String user = userOnShard(3, 0);
            List<Future<Decision>> all = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                String id = "r" + i;
                all.add(callers.submit(() -> engine.decide(payment(id, user, "P1", 100))));
                if (i == 0) {
                    stall.reached.await(); // or it could still be in the queue when the rest arrive
                }
            }
            // The time limit is 30 s, so anything that answers now did not wait for it.
            long until = System.nanoTime() + 10_000_000_000L;
            while (all.stream().filter(Future::isDone).count() < 95 && System.nanoTime() < until) {
                LockSupport.parkNanos(1_000_000);
            }
            long answered = all.stream().filter(Future::isDone).count();
            stall.release.countDown(); // before any check: closing waits for every caller
            assertThat(answered).isEqualTo(95); // 1 being applied, 4 queued
            int overloads = 0;
            for (Future<Decision> f : all) {
                overloads += f.get().fallback() == Fallback.FALLBACK_OVERLOAD ? 1 : 0;
            }
            assertThat(overloads).isEqualTo(95);
        }
    }

    @Test
    void aDeadShardMeansOverloadAtOnceAndAnUnknownShardSeq() {
        int victim = 1;
        DecisionEngine engine = engine(userCounter(1, PATIENT), clock, 64, 64, new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                if (shardId == victim) {
                    throw new StackOverflowError("injected");
                }
            }
        });
        engine.start();
        String user = userOnShard(victim, 0);
        assertThat(engine.decide(payment("r1", user, "P1", 100)).fallback()).isEqualTo(Fallback.FALLBACK_OVERLOAD);
        assertThat(engine.decide(payment("r2", user, "P1", 100)).fallback()).isEqualTo(Fallback.FALLBACK_OVERLOAD);
        engine.close();

        List<DecisionRecord> records = drain(engine);
        assertThat(records.get(0).shardTouches())
                .singleElement()
                .satisfies(t -> assertThat(t.shardSeq()).isEqualTo(ShardTouch.UNKNOWN_SEQ));
        assertThat(records.get(1).shardTouches()).as("refused, so not touched").isEmpty();
        assertThatThrownBy(() -> engine.decide(payment("r3", user, "P1", 100)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void concurrentDuplicatesShareOneEvaluation() throws Exception {
        int ids = 300;
        int copies = 20;
        DecisionEngine engine = engine(userCounter(1, PATIENT), clock);
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            engine.start();
            for (int i = 0; i < ids; i++) {
                DecisionRequest request = payment("dup" + i, "U1", "P1", 100);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<Decision>> all = new ArrayList<>();
                for (int c = 0; c < copies; c++) {
                    all.add(callers.submit(() -> {
                        go.await();
                        return engine.decide(request);
                    }));
                }
                go.countDown();
                Set<Long> decisionIds = ConcurrentHashMap.newKeySet();
                int first = 0;
                for (Future<Decision> f : all) {
                    decisionIds.add(f.get().decisionId());
                    first += f.get().idempotentReplay() ? 0 : 1;
                }
                assertThat(decisionIds).hasSize(1);
                assertThat(first).isEqualTo(1);
            }
            engine.close();
            assertThat(engine.stats().repeatsAnswered() + engine.stats().repeatsWaiting())
                    .isEqualTo((long) ids * (copies - 1));
            List<DecisionRecord> records = drain(engine);
            assertThat(records).hasSize(ids);
            assertThat(records.stream()
                            .mapToLong(r -> r.shardTouches().getFirst().shardSeq())
                            .max())
                    .hasValue(ids);
        }
    }

    @Test
    void repeatsAreRememberedForTenMinutesAndConflictsAreRefused() {
        try (DecisionEngine engine = engine(userCounter(1, PATIENT), clock)) {
            engine.start();
            Decision first = engine.decide(payment("r1", "U1", "P1", 100));
            for (Duration wait : List.of(Duration.ofSeconds(1), Duration.ofMinutes(5), Duration.ofSeconds(298))) {
                clock.advance(wait);
                Decision again = engine.decide(payment("r1", "U1", "P1", 100));
                assertThat(again).isEqualTo(first.asReplay());
            }
            assertThatThrownBy(() -> engine.decide(payment("r1", "U1", "P1", 101)))
                    .isInstanceOf(IdempotencyConflictException.class);
            assertThat(engine.stats().conflicts()).isEqualTo(1);

            clock.advance(Duration.ofSeconds(2));
            Decision later = engine.decide(payment("r1", "U1", "P1", 100));
            assertThat(later.idempotentReplay()).isFalse();
            assertThat(later.decisionId()).isGreaterThan(first.decisionId());
        }
    }

    /** TS-05: every rule names its version, so a decision that mixes two rule sets is visible. */
    @Test
    void publishStormNeverMixesTwoRuleSetsOrProfileLoads() throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        ConcurrentLinkedQueue<Throwable> problems = new ConcurrentLinkedQueue<>();
        FaultHooks sometimesSlow = new FaultHooks() {
            private int n; // only shard 0 touches it

            @Override
            public void beforeShardApply(int shardId) {
                if (shardId == 0 && ++n % 200 == 0) {
                    LockSupport.parkNanos(2_000_000);
                }
            }
        };
        DecisionEngine engine = engine(tagged(1), clock, 4_096, 65_536, sometimesSlow);
        engine.publish(profiles(1));
        engine.start();

        List<DecisionRecord> records = new ArrayList<>();
        Thread journal = Thread.ofPlatform().start(() -> {
            while (!stop.get()) {
                List<DecisionRecord> batch = drain(engine);
                records.addAll(batch);
                if (batch.isEmpty()) {
                    LockSupport.parkNanos(100_000);
                }
            }
        });
        AtomicBoolean loadDone = new AtomicBoolean();
        AtomicLong published = new AtomicLong(1);
        List<Thread> callers = new ArrayList<>();
        for (int t = 0; t < 32; t++) {
            int caller = t;
            callers.add(Thread.ofVirtual().start(() -> {
                try {
                    for (int i = 0; !loadDone.get(); i++) {
                        long before = published.get();
                        Decision d = engine.decide(payment(caller + "-" + i, "U" + i % 500, "P" + i % 50, 300));
                        assertThat(d.ruleSetVersion()).as("FR-34").isGreaterThanOrEqualTo(before);
                    }
                } catch (Throwable e) {
                    problems.add(e);
                }
            }));
        }
        long until = System.nanoTime() + 5_000_000_000L;
        long version = 1;
        while (System.nanoTime() < until) {
            version++;
            engine.publish(tagged(version));
            published.set(version);
            engine.publish(profiles(version));
            LockSupport.parkNanos(500_000);
        }
        loadDone.set(true);
        for (Thread caller : callers) {
            caller.join();
        }
        engine.close();
        stop.set(true);
        journal.join();
        records.addAll(drain(engine));

        assertThat(problems).isEmpty();
        assertThat(version).as("publishes").isGreaterThan(100);
        assertThat(records).hasSizeGreaterThan(1_000);
        assertThat(records.stream().map(r -> r.decision().ruleSetVersion()).distinct())
                .hasSizeGreaterThan(50);
        for (DecisionRecord r : records) {
            checkOneVersion(r);
        }
    }

    private static void checkOneVersion(DecisionRecord r) {
        Decision d = r.decision();
        long v = d.ruleSetVersion();
        if (d.fallback() != Fallback.NONE) {
            // Threshold is v x 100 paise and every amount is 300.
            assertThat(d.action()).isEqualTo(300 <= v * 100 ? DecisionAction.ALLOW : DecisionAction.REVIEW);
            return;
        }
        assertThat(d.reasons()).containsExactly("V" + v + "_LIVE_A", "V" + v + "_LIVE_B", "V" + v + "_LIVE_C");
        assertThat(r.shadowMatches()).containsExactly("V" + v + "_SHADOW_A");
        for (FeatureField field :
                List.of(FeatureField.PROFILE_USER_ACCOUNT_AGE_DAYS, FeatureField.PROFILE_USER_TXN_COUNT_30D)) {
            assertThat(r.facts().getLong(r.ruleSet().slots().slotOf(new Fact.Field(field))))
                    .as("profile tag")
                    .isEqualTo(d.profileVersion());
        }
    }

    /** Odd and even versions keep different counters, so shards switch layout on every publish. */
    private static RuleSet tagged(long v) {
        String tag = "V" + v + "_";
        String counters = v % 2 == 0 ? "count(user, 1h) >= 0" : "sum(user, 24h) >= 0 && count(payee, 1m) >= 0";
        return rules(
                v,
                new RuleSetConfig(Duration.ofMillis(20), v * 100),
                live(tag + "LIVE_A", counters, BLOCK),
                live(tag + "LIVE_B", "profile.user.account_age_days >= 0", REVIEW),
                live(tag + "LIVE_C", "distinct_payers(payee, 1h) >= 0", CHALLENGE),
                rule(tag + "SHADOW_A", Checkpoint.PAYMENT, "profile.user.txn_count_30d >= 0", BLOCK, RuleMode.SHADOW));
    }

    private static ProfileSet profiles(long version) {
        Map<String, UserProfile> users = new HashMap<>();
        for (int i = 0; i < 500; i++) {
            users.put("U" + i, new UserProfile(version, version, version, version));
        }
        return new ProfileSet(version, users, Map.of());
    }
}
