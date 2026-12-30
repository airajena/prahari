package io.github.airajena.prahari.core.decision;

import static io.github.airajena.prahari.core.decision.Engines.PATIENT;
import static io.github.airajena.prahari.core.decision.Engines.addPayee;
import static io.github.airajena.prahari.core.decision.Engines.drain;
import static io.github.airajena.prahari.core.decision.Engines.engine;
import static io.github.airajena.prahari.core.decision.Engines.live;
import static io.github.airajena.prahari.core.decision.Engines.payment;
import static io.github.airajena.prahari.core.decision.Engines.rule;
import static io.github.airajena.prahari.core.decision.Engines.rules;
import static io.github.airajena.prahari.core.decision.Engines.runShards;
import static io.github.airajena.prahari.core.decision.Engines.step;
import static io.github.airajena.prahari.core.rule.RuleAction.BLOCK;
import static io.github.airajena.prahari.core.rule.RuleAction.CHALLENGE;
import static io.github.airajena.prahari.core.rule.RuleAction.REVIEW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import io.github.airajena.prahari.core.counter.Window;
import io.github.airajena.prahari.core.profile.PayeeProfile;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.profile.UserProfile;
import io.github.airajena.prahari.core.rule.Fact;
import io.github.airajena.prahari.core.rule.Rollout;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The pipeline on one thread: no shard threads, no real time, so every run is identical. */
class DecisionStepsTest {

    private final Engines.ManualClock clock = new Engines.ManualClock();

    @Test
    void returnsEachActionAndAllowWithoutReasonsWhenNothingMatches() {
        DecisionEngine engine = engine(
                rules(
                        7,
                        PATIENT,
                        live("CHALLENGE_1K", "txn.amount >= 1000", CHALLENGE),
                        live("REVIEW_5K", "txn.amount >= 5000", REVIEW),
                        live("BLOCK_9K", "txn.amount >= 9000", BLOCK),
                        live("ANOTHER_REVIEW", "txn.amount >= 5000", REVIEW),
                        rule(
                                "PAYEE_BURST",
                                Checkpoint.ADD_PAYEE,
                                "count(user, 1h, ADD_PAYEE) >= 2",
                                CHALLENGE,
                                RuleMode.LIVE)),
                clock);

        Decision allow = step(engine, payment("r1", "U1", "P1", 100));
        assertThat(allow.action()).isEqualTo(DecisionAction.ALLOW);
        assertThat(allow.reasons()).isEmpty();
        assertThat(allow.ruleSetVersion()).isEqualTo(7);
        assertThat(allow.fallback()).isEqualTo(Fallback.NONE);

        assertThat(step(engine, payment("r2", "U1", "P1", 100_000)).action()).isEqualTo(DecisionAction.CHALLENGE);
        assertThat(step(engine, payment("r3", "U1", "P1", 500_000)).action()).isEqualTo(DecisionAction.REVIEW);

        Decision block = step(engine, payment("r4", "U1", "P1", 900_000));
        assertThat(block.action()).isEqualTo(DecisionAction.BLOCK);
        assertThat(block.reasons())
                .as("strictest first, then by ID")
                .containsExactly("BLOCK_9K", "ANOTHER_REVIEW", "REVIEW_5K", "CHALLENGE_1K");
        assertThat(block.decisionId()).isEqualTo(allow.decisionId() + 3);

        assertThat(step(engine, addPayee("a1", "U1", "P1")).action()).isEqualTo(DecisionAction.ALLOW);
        assertThat(step(engine, addPayee("a2", "U1", "P2")).action()).isEqualTo(DecisionAction.ALLOW);
        assertThat(step(engine, addPayee("a3", "U1", "P3")).action()).isEqualTo(DecisionAction.CHALLENGE);
    }

    @Test
    void shadowRulesAreRecordedButNeverChangeTheDecision() {
        DecisionEngine engine = engine(
                rules(
                        1,
                        PATIENT,
                        rule("SHADOW_BLOCK", Checkpoint.PAYMENT, "txn.amount > 0", BLOCK, RuleMode.SHADOW),
                        live("LIVE_CHALLENGE", "txn.amount >= 1000", CHALLENGE)),
                clock);
        Decision small = step(engine, payment("r1", "U1", "P1", 100));
        Decision large = step(engine, payment("r2", "U1", "P1", 100_000));

        assertThat(small.action()).isEqualTo(DecisionAction.ALLOW);
        assertThat(small.reasons()).isEmpty();
        assertThat(large.action()).isEqualTo(DecisionAction.CHALLENGE);
        assertThat(large.reasons()).containsExactly("LIVE_CHALLENGE");
        assertThat(drain(engine)).allSatisfy(r -> assertThat(r.shadowMatches()).containsExactly("SHADOW_BLOCK"));
    }

    @Test
    void aRuleIsLiveInsideItsRolloutAndWatchedOutside() {
        Rollout half = new Rollout(50, null);
        DecisionEngine engine =
                engine(rules(1, PATIENT, live("HALF", "txn.amount > 0", BLOCK).with(half)), clock);
        int blocked = 0;
        for (int i = 0; i < 40; i++) {
            String user = "U" + i;
            Decision decision = step(engine, payment("r" + i, user, "P1", 100));
            DecisionRecord written = drain(engine).getFirst();
            if (half.isLiveFor("HALF", user)) {
                blocked++;
                assertThat(decision.action()).isEqualTo(DecisionAction.BLOCK);
                assertThat(decision.reasons()).containsExactly("HALF");
                assertThat(written.shadowMatches()).isEmpty();
            } else {
                assertThat(decision.action()).isEqualTo(DecisionAction.ALLOW);
                assertThat(decision.reasons()).isEmpty();
                assertThat(written.shadowMatches()).containsExactly("HALF");
            }
        }
        assertThat(blocked).as("payers on both sides").isBetween(1, 39);
    }

    @Test
    void outsideItsSegmentARuleIsNotEvenWatched() {
        DecisionEngine engine = engine(
                rules(
                        1,
                        PATIENT,
                        // No condition reads the category, so the segment itself must ask for it.
                        live("LIVE_ONE", "txn.amount > 0", BLOCK)
                                .with(new Rollout(100, "txn.merchant_category == \"games\"")),
                        rule("SHADOW_ONE", Checkpoint.PAYMENT, "txn.amount > 0", REVIEW, RuleMode.SHADOW)
                                .with(new Rollout(0, "txn.merchant_category == \"games\""))),
                clock);
        DecisionRequest games =
                new DecisionRequest("r1", Checkpoint.PAYMENT, "U1", "D1", "P1", 100, "games", false, false);
        DecisionRequest food =
                new DecisionRequest("r2", Checkpoint.PAYMENT, "U1", "D1", "P1", 100, "food", false, false);

        assertThat(step(engine, games).reasons()).containsExactly("LIVE_ONE");
        assertThat(step(engine, food).action()).isEqualTo(DecisionAction.ALLOW);
        assertThat(drain(engine))
                .extracting(DecisionRecord::shadowMatches)
                .containsExactly(List.of("SHADOW_ONE"), List.of());
    }

    @Test
    void aFailingRuleIsRecordedAndTheOthersStillDecide() {
        DecisionEngine engine = engine(
                rules(
                        1,
                        PATIENT,
                        live("DIVIDES", "10 / count(user, 1h) > 100", BLOCK),
                        live("ALWAYS", "txn.amount > 0", CHALLENGE)),
                clock);
        Decision d = step(engine, payment("r1", "U1", "P1", 100));
        assertThat(d.action()).isEqualTo(DecisionAction.CHALLENGE);
        assertThat(drain(engine).getFirst().ruleErrors()).containsExactly("DIVIDES");
    }

    @Test
    void blockedAttemptsAreCountedAndADecisionSeesOnlyWhatCameBefore() {
        DecisionEngine engine = engine(rules(1, PATIENT, live("THIRD_TRY", "count(user, 1h) >= 2", BLOCK)), clock);
        assertThat(step(engine, payment("r1", "U1", "P1", 100)).action()).isEqualTo(DecisionAction.ALLOW);
        assertThat(step(engine, payment("r2", "U1", "P1", 100)).action()).isEqualTo(DecisionAction.ALLOW);
        assertThat(step(engine, payment("r3", "U1", "P1", 100)).action()).isEqualTo(DecisionAction.BLOCK);
        step(engine, payment("r4", "U1", "P1", 100));

        List<DecisionRecord> records = drain(engine);
        int slot = records.getFirst().ruleSet().slots().slotOf(countUser1h());
        assertThat(records.stream().map(r -> r.facts().getLong(slot))).containsExactly(0L, 1L, 2L, 3L);

        clock.advance(Duration.ofHours(2));
        assertThat(step(engine, payment("r5", "U1", "P1", 100)).action()).isEqualTo(DecisionAction.ALLOW);
    }

    private static Fact countUser1h() {
        return new Fact.Counter(
                new CounterSpec(EntityType.USER, CounterKind.COUNT, Window.ONE_HOUR, Checkpoint.PAYMENT));
    }

    @Test
    void onlyCountersInTheCurrentRuleSetAreKept() {
        DecisionEngine engine = engine(rules(1, PATIENT, live("NO_COUNTERS", "txn.amount > 0", REVIEW)), clock);
        step(engine, payment("r1", "U1", "P1", 100));
        assertThat(keys(engine)).isZero();
        assertThat(drain(engine).getFirst().shardTouches()).isEmpty();

        engine.publish(rules(2, PATIENT, live("BY_USER", "count(user, 1h) >= 100", REVIEW)));
        step(engine, payment("r2", "U1", "P1", 100));
        assertThat(keys(engine)).as("the user key only").isEqualTo(1);
    }

    private static int keys(DecisionEngine engine) {
        int total = 0;
        for (int i = 0; i < engine.shards().size(); i++) {
            total += engine.shards().shard(i).keyCount();
        }
        return total;
    }

    @Test
    void aCounterReadOnlyAtTheOtherCheckpointIsStillFed() {
        DecisionEngine engine = engine(
                rules(1, PATIENT, live("NEW_PAYEES_THEN_PAY", "count(user, 24h, ADD_PAYEE) >= 2", CHALLENGE)), clock);
        step(engine, addPayee("a1", "U1", "P1"));
        step(engine, addPayee("a2", "U1", "P2"));
        assertThat(step(engine, payment("r1", "U1", "P1", 100)).action()).isEqualTo(DecisionAction.CHALLENGE);
        assertThat(step(engine, payment("r2", "U2", "P1", 100)).action()).isEqualTo(DecisionAction.ALLOW);
    }

    @Test
    void missingProfilesUseDefaultsAndKnownOnesAreUsed() {
        DecisionEngine engine = engine(
                rules(
                        1,
                        PATIENT,
                        live("NO_PROFILE", "!profile.user.exists && !profile.payee.exists", CHALLENGE),
                        live("YOUNG_PAYEE", "profile.payee.account_age_days < 7", REVIEW),
                        live(
                                "ABOVE_USUAL",
                                "profile.user.txn_count_30d >= 5 && txn.amount > 2 * profile.user.max_amount_30d",
                                BLOCK)),
                clock);
        Decision unknown = step(engine, payment("r1", "U1", "P1", 50_000));
        assertThat(unknown.reasons()).containsExactly("YOUNG_PAYEE", "NO_PROFILE");
        assertThat(unknown.profileVersion()).isZero();

        engine.publish(new ProfileSet(
                3,
                Map.of("U1", new UserProfile(400, 20, 5_000, 10_000)),
                Map.of("P1", new PayeeProfile(900, 50, true))));
        Decision known = step(engine, payment("r2", "U1", "P1", 50_000));
        assertThat(known.reasons()).containsExactly("ABOVE_USUAL");
        assertThat(known.profileVersion()).isEqualTo(3);
        assertThatThrownBy(() -> engine.publish(ProfileSet.EMPTY)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aRequestKeepsTheRulesAndProfilesItStartedWith() {
        DecisionEngine engine = engine(
                rules(1, PATIENT, live("OLD_RULE", "count(user, 1h) >= 0 && !profile.user.exists", REVIEW)), clock);
        PendingDecision early = engine.begin(payment("r1", "U1", "P1", 100));

        RuleSet next = rules(2, PATIENT, live("NEW_RULE", "sum(user, 24h) >= 0", BLOCK));
        engine.publish(next);
        engine.publish(new ProfileSet(9, Map.of("U1", UserProfile.MISSING), Map.of()));
        assertThat(step(engine, payment("r2", "U1", "P1", 100)).reasons()).containsExactly("NEW_RULE");

        assertThat(early.reserve() && early.scatter()).isTrue();
        runShards(engine);
        assertThat(early.gather(System.nanoTime())).isTrue();
        Decision d = early.decide();
        assertThat(d.reasons()).containsExactly("OLD_RULE");
        assertThat(d.ruleSetVersion()).isEqualTo(1);
        assertThat(d.profileVersion()).isZero();
        assertThatThrownBy(() -> engine.publish(next)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void timeoutFallbackDependsOnAmountAndCheckpoint() {
        RuleSetConfig config = new RuleSetConfig(Duration.ofMillis(20), 200_000);
        DecisionEngine engine = engine(
                rules(1, config, live("COUNTED", "count(user, 1h) + count(user, 1h, ADD_PAYEE) > 99", BLOCK)), clock);

        assertThat(timedOut(engine, payment("r1", "U1", "P1", 200_000)).action())
                .isEqualTo(DecisionAction.ALLOW);
        Decision large = timedOut(engine, payment("r2", "U1", "P1", 200_001));
        assertThat(large.action()).isEqualTo(DecisionAction.REVIEW);
        assertThat(large.reasons()).containsExactly("FALLBACK_TIMEOUT");
        assertThat(timedOut(engine, addPayee("a1", "U1", "P1")).action()).isEqualTo(DecisionAction.ALLOW);
    }

    private static Decision timedOut(DecisionEngine engine, DecisionRequest request) {
        PendingDecision pending = engine.begin(request);
        assertThat(pending.reserve() && pending.scatter()).isTrue();
        assertThat(pending.gather(System.nanoTime())).isFalse();
        return pending.decide();
    }

    @Test
    void aLateReplyIsStillCountedAndKeepsItsShardSeqInTheRecord() {
        DecisionEngine engine = engine(rules(1, PATIENT, live("SECOND", "count(user, 1h) >= 1", BLOCK)), clock);
        PendingDecision late = engine.begin(payment("r1", "U1", "P1", 100));
        assertThat(late.reserve() && late.scatter()).isTrue();
        assertThat(late.gather(System.nanoTime())).isFalse();
        assertThat(late.decide().fallback()).isEqualTo(Fallback.FALLBACK_TIMEOUT);

        assertThat(late.repliesArrived()).isFalse();
        assertThatThrownBy(late::record).isInstanceOf(IllegalStateException.class);
        assertThat(drain(engine)).isEmpty();

        runShards(engine);
        late.record();
        DecisionRecord record = drain(engine).getFirst();
        assertThat(record.facts()).isNull();
        assertThat(record.shardTouches())
                .singleElement()
                .satisfies(t -> assertThat(t.shardSeq()).isEqualTo(1));
        assertThat(step(engine, payment("r2", "U1", "P1", 100)).action()).isEqualTo(DecisionAction.BLOCK);
    }

    @Test
    void aFullJournalTurnsRequestsAwayBeforeAnyCounterChanges() {
        DecisionEngine engine = engine(
                rules(1, PATIENT, live("COUNTED", "count(user, 1h) >= 99", BLOCK)), clock, 64, 2, FaultHooks.NONE);
        step(engine, payment("r1", "U1", "P1", 100));
        step(engine, payment("r2", "U1", "P1", 100));

        Decision refused = step(engine, payment("r3", "U1", "P1", 300_000));
        assertThat(refused.fallback()).isEqualTo(Fallback.FALLBACK_OVERLOAD);
        assertThat(refused.reasons()).containsExactly("FALLBACK_OVERLOAD");
        assertThat(refused.action()).isEqualTo(DecisionAction.REVIEW);

        assertThat(drain(engine)).hasSize(2);
        step(engine, payment("r4", "U1", "P1", 100));
        DecisionRecord fourth = drain(engine).getFirst();
        assertThat(fourth.facts().getLong(fourth.ruleSet().slots().slotOf(countUser1h())))
                .as("r3 was not counted")
                .isEqualTo(2);
    }

    @Test
    void aFullShardQueueFallsBackAndTheRecordListsOnlyShardsThatAccepted() {
        DecisionEngine engine = engine(
                rules(1, PATIENT, live("TWO_KEYS", "count(user, 1h) + count(payee, 1h) > 99", BLOCK)),
                clock,
                2,
                64,
                FaultHooks.NONE);
        String payee = payeeOnAnotherShardThan(engine, "U1");
        int payeeShard = engine.shards().shardOf(KeyHashing.payee(payee));

        // Fill only the payee's shard: two waiting requests whose user keys live there too.
        for (int i = 0, filled = 0; filled < 2; i++) {
            String user = "F" + i;
            if (engine.shards().shardOf(KeyHashing.user(user)) == payeeShard) {
                PendingDecision filler = engine.begin(payment("f" + i, user, payee, 100));
                assertThat(filler.reserve() && filler.scatter()).isTrue();
                filled++;
            }
        }
        PendingDecision partial = engine.begin(payment("r1", "U1", payee, 100));
        assertThat(partial.reserve()).isTrue();
        assertThat(partial.scatter()).isFalse();
        assertThat(partial.decide().fallback()).isEqualTo(Fallback.FALLBACK_OVERLOAD);
        runShards(engine);
        partial.record();

        DecisionRecord record = drain(engine).getFirst();
        assertThat(record.shardTouches()).singleElement().satisfies(t -> {
            assertThat(t.shardId()).isNotEqualTo(payeeShard);
            assertThat(t.shardSeq()).isEqualTo(1);
        });
    }

    private static String payeeOnAnotherShardThan(DecisionEngine engine, String user) {
        int userShard = engine.shards().shardOf(KeyHashing.user(user));
        for (int i = 0; ; i++) {
            if (engine.shards().shardOf(KeyHashing.payee("P" + i)) != userShard) {
                return "P" + i;
            }
        }
    }

    @Test
    void timeLimitAndThresholdComeFromTheRuleSet() {
        DecisionEngine engine = engine(rules(1, PATIENT, live("COUNTED", "count(user, 1h) > 99", BLOCK)), clock);
        engine.publish(rules(
                2, new RuleSetConfig(Duration.ofMillis(5), 50_000), live("COUNTED", "count(user, 1h) > 99", BLOCK)));
        assertThat(timedOut(engine, payment("r1", "U1", "P1", 50_001)).action()).isEqualTo(DecisionAction.REVIEW);
    }

    @Test
    void waitingForShardsEndsBeforeTheTimeLimitBecauseThreadsWakeLate() {
        RuleSetConfig config = new RuleSetConfig(Duration.ofSeconds(100), 200_000);
        DecisionEngine engine = engine(rules(1, config, live("COUNTED", "count(user, 1h) > 99", BLOCK)), clock);
        long left = engine.begin(payment("r1", "U1", "P1", 100)).deadlineNanos() - System.nanoTime();
        assertThat(Duration.ofNanos(left)).isBetween(Duration.ofSeconds(80), Duration.ofSeconds(90));
    }

    @Test
    void fingerprintIsPinnedAndDependsOnEveryDetail() {
        DecisionRequest base =
                new DecisionRequest("r1", Checkpoint.PAYMENT, "U1", "D1", "P1", 100, "5411", false, false);
        List<DecisionRequest> others = List.of(
                new DecisionRequest("r1", Checkpoint.ADD_PAYEE, "U1", "D1", "P1", 100, "5411", false, false),
                new DecisionRequest("r1", Checkpoint.PAYMENT, "U2", "D1", "P1", 100, "5411", false, false),
                new DecisionRequest("r1", Checkpoint.PAYMENT, "U1", "D2", "P1", 100, "5411", false, false),
                new DecisionRequest("r1", Checkpoint.PAYMENT, "U1", "D1", "P2", 100, "5411", false, false),
                new DecisionRequest("r1", Checkpoint.PAYMENT, "U1", "D1", "P1", 101, "5411", false, false),
                new DecisionRequest("r1", Checkpoint.PAYMENT, "U1", "D1", "P1", 100, "", false, false),
                new DecisionRequest("r1", Checkpoint.PAYMENT, "U1", "D1", "P1", 100, "5411", true, false),
                new DecisionRequest("r1", Checkpoint.PAYMENT, "U1", "D1", "P1", 100, "5411", false, true),
                new DecisionRequest("r1", Checkpoint.PAYMENT, "U1P", "D1", "1", 100, "5411", false, false));
        Set<Long> all = new HashSet<>(Set.of(base.fingerprint()));
        others.forEach(o -> all.add(o.fingerprint()));
        assertThat(all).hasSize(others.size() + 1);
        assertThat(new DecisionRequest("other-id", Checkpoint.PAYMENT, "U1", "D1", "P1", 100, "5411", false, false)
                        .fingerprint())
                .isEqualTo(base.fingerprint());
        assertThat(base.fingerprint())
                .as("stored in the journal: must never change")
                .isEqualTo(-7832126726715079818L);
    }
}
