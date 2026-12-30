package io.github.airajena.prahari.core.decision;

import static io.github.airajena.prahari.core.decision.Engines.PATIENT;
import static io.github.airajena.prahari.core.decision.Engines.T0;
import static io.github.airajena.prahari.core.decision.Engines.drain;
import static io.github.airajena.prahari.core.decision.Engines.drainAll;
import static io.github.airajena.prahari.core.decision.Engines.live;
import static io.github.airajena.prahari.core.decision.Engines.payment;
import static io.github.airajena.prahari.core.decision.Engines.rules;
import static io.github.airajena.prahari.core.decision.Engines.runShards;
import static io.github.airajena.prahari.core.decision.Engines.step;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import io.github.airajena.prahari.core.counter.Window;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Outcomes of payments on their way into the counters (FR-52, FR-53, FR-55), on one thread. */
class OutcomeFeedTest {

    private static final long HOUR = 3_600_000_000L;

    private final RuleSet rules = rules(
            1,
            PATIENT,
            live("USER_FAILS", "failed_count(user, 1h) >= 2", RuleAction.CHALLENGE),
            live("PAYEE_FAILS", "failed_count(payee, 24h) >= 2", RuleAction.CHALLENGE),
            live("PAID", "success_sum(payee, 24h) == 12.50", RuleAction.REVIEW));

    private volatile int doomedShard = -1;

    private DecisionEngine engine(int shardQueue, int journalQueue) {
        return new DecisionEngine(
                new EngineConfig(4, QueueType.DEFAULT, shardQueue, journalQueue, Set.of("GIANT")),
                rules,
                ProfileSet.EMPTY,
                new Sequencer(new Engines.ManualClock(), 0),
                new FaultHooks() {
                    @Override
                    public void beforeShardApply(int shardId) {
                        if (shardId == doomedShard) {
                            throw new StackOverflowError("asked for by the test");
                        }
                    }
                });
    }

    private static PaymentOutcome outcome(EventType type, String user, String payee, long eventMicros, long offset) {
        return new PaymentOutcome(type, "r" + offset, user, "D-" + user, payee, 1_250, eventMicros, 2, offset);
    }

    private static void count(DecisionEngine engine, PaymentOutcome outcome) {
        assertThat(engine.outcomes().begin(outcome)).isTrue();
        while (!engine.outcomes().step()) {
            runShards(engine);
        }
    }

    private static List<String> reasons(DecisionEngine engine, String user, String payee) {
        return step(engine, payment("p-" + user + "-" + payee, user, payee, 100))
                .reasons();
    }

    @Test
    void outcomesCountForEveryoneInvolved() {
        DecisionEngine engine = engine(64, 1_024);
        count(engine, outcome(EventType.FAILED, "U1", "P1", T0, 0));
        count(engine, outcome(EventType.FAILED, "U1", "P2", T0 - 2 * HOUR, 1));
        count(engine, outcome(EventType.FAILED, "U2", "P1", T0 - 2 * HOUR, 2));
        count(engine, outcome(EventType.SUCCESS, "U2", "P3", T0, 3));
        count(engine, outcome(EventType.CHARGEBACK, "U2", "P3", T0, 4)); // no rule asks for these
        assertThat(engine.outcomes().positions()).isEqualTo(Map.of(2, 4L));

        assertThat(reasons(engine, "U1", "P9"))
                .as("one of the two was too long ago for an hour")
                .isEmpty();
        assertThat(reasons(engine, "U9", "P1")).containsExactly("PAYEE_FAILS");
        assertThat(reasons(engine, "U9", "P3")).containsExactly("PAID");
        count(engine, outcome(EventType.FAILED, "U1", "P4", T0, 5));
        assertThat(reasons(engine, "U1", "P8")).containsExactly("USER_FAILS");
    }

    @Test
    void theJournalRecordHasTheKeysThatWereCounted() {
        DecisionEngine engine = engine(64, 1_024);
        count(engine, outcome(EventType.FAILED, "U1", "P1", T0 - HOUR, 0));
        count(engine, outcome(EventType.CHARGEBACK, "U1", "P1", T0, 1));
        count(engine, outcome(EventType.FAILED, "U1", "P1", T0 - 24 * HOUR, 2));
        count(engine, outcome(EventType.FAILED, "U1", "P1", T0 + HOUR, 3));
        List<OutcomeRecord> records =
                drainAll(engine).stream().map(OutcomeRecord.class::cast).toList();
        assertThat(records).extracting(r -> r.outcome().offset()).containsExactly(0L, 1L, 2L, 3L);
        assertThat(records.get(0).shardTouches())
                .flatExtracting(ShardTouch::keys)
                .containsExactlyInAnyOrder(
                        new ShardTouch.Key(EntityType.USER, KeyHashing.user("U1")),
                        new ShardTouch.Key(EntityType.PAYEE, KeyHashing.payee("P1")));
        int payerShard = engine.shards().shardOf(KeyHashing.user("U1"));
        for (int notCounted : List.of(1, 2)) {
            assertThat(records.get(notCounted).shardTouches())
                    .as("a shard hears of it, but no key")
                    .singleElement()
                    .matches(t -> t.shardId() == payerShard && t.keys().isEmpty() && t.shardSeq() >= 0);
        }
        assertThat(records.get(3).outcome().eventMicros())
                .as("nothing happens after it was heard of")
                .isEqualTo(records.get(3).receiveMicros());
        assertThat(engine.shards().feedOffsets()).containsExactly(-1, -1, 3);
    }

    @Test
    void anOutcomeWithoutADeviceCountsForTheOthers() {
        DecisionEngine engine = engine(64, 1_024);
        count(engine, new PaymentOutcome(EventType.FAILED, "r", "U1", "", "P1", 100, T0, 0, 0));
        assertThat(drainAll(engine)).hasSize(1);
    }

    @Test
    void theOldestBucketOfTheLongestWindowStillCounts() {
        long bucket = Window.ONE_DAY.bucketMicros();
        long oldest = (Window.ONE_DAY.bucketOf(T0) - Window.BUCKETS + 1) * bucket;
        assertThat(OutcomeFeed.isTooOld(oldest, T0)).isFalse();
        assertThat(OutcomeFeed.isTooOld(oldest - 1, T0)).isTrue();

        DecisionEngine engine = engine(64, 1_024);
        count(engine, outcome(EventType.FAILED, "U1", "P1", oldest, 0));
        count(engine, outcome(EventType.FAILED, "U2", "P1", oldest, 1));
        count(engine, outcome(EventType.FAILED, "U1", "P2", oldest - 1, 2));
        count(engine, outcome(EventType.FAILED, "U2", "P2", oldest - 1, 3));
        assertThat(reasons(engine, "U3", "P1")).containsExactly("PAYEE_FAILS");
        assertThat(reasons(engine, "U3", "P2")).isEmpty();
    }

    @Test
    void whatTheJournalCannotTakeIsNotCounted() {
        DecisionEngine engine = engine(64, 2);
        count(engine, outcome(EventType.FAILED, "U1", "P1", T0, 0));
        count(engine, outcome(EventType.FAILED, "U1", "P1", T0, 1));
        PaymentOutcome third = outcome(EventType.FAILED, "U1", "P1", T0, 2);
        assertThat(engine.outcomes().begin(third)).isFalse();
        assertThat(engine.outcomes().apply(third, () -> true)).isFalse();
        assertThat(engine.outcomes().positions()).isEqualTo(Map.of(2, 1L));
        drainAll(engine);
        count(engine, third);
        assertThat(engine.journal().unfinished()).isZero();
    }

    @Test
    void aFullShardIsAskedAgainAndCountsOnce() {
        DecisionEngine engine = engine(2, 1_024);
        int shard = engine.shards().shardOf(KeyHashing.user("U1"));
        PendingDecision[] waiting = new PendingDecision[2];
        for (int i = 0; i < 2; i++) { // both fill a place in the queue of the user's shard
            waiting[i] = engine.begin(payment("w" + i, "U1", "P" + i, 100));
            assertThat(waiting[i].reserve()).isTrue();
            waiting[i].scatter();
        }
        assertThat(engine.shards().shard(shard).queueSize()).isEqualTo(2);
        assertThat(engine.outcomes().begin(outcome(EventType.FAILED, "U1", "P1", T0, 0)))
                .isTrue();
        assertThat(engine.outcomes().step()).isFalse();
        assertThatThrownBy(() -> engine.outcomes().begin(outcome(EventType.FAILED, "U1", "P1", T0, 1)))
                .isInstanceOf(IllegalStateException.class);
        while (!engine.outcomes().step()) {
            runShards(engine);
        }
        for (PendingDecision one : waiting) {
            one.decide();
            runShards(engine);
            one.record();
        }
        count(engine, outcome(EventType.FAILED, "U1", "P7", T0, 1));
        assertThat(reasons(engine, "U1", "P8")).containsExactly("USER_FAILS");
    }

    @Test
    void aDeadShardStopsTheFeedAfterTheOutcomeItDiedWith() {
        DecisionEngine engine = engine(64, 1_024);
        doomedShard = engine.shards().shardOf(KeyHashing.user("U1"));
        assertThat(engine.outcomes().begin(outcome(EventType.FAILED, "U1", "P1", T0, 0)))
                .isTrue();
        while (!engine.outcomes().step()) {
            for (int i = 0; i < 4; i++) {
                engine.shards().shard(i).step();
            }
        }
        OutcomeRecord record = (OutcomeRecord) drainAll(engine).getFirst();
        assertThat(record.shardTouches())
                .filteredOn(t -> t.shardId() == doomedShard)
                .singleElement()
                .matches(t -> t.shardSeq() == ShardTouch.UNKNOWN_SEQ);
        PaymentOutcome next = outcome(EventType.FAILED, "U1", "P1", T0, 1);
        assertThat(engine.outcomes().begin(next)).isFalse();
        assertThat(engine.outcomes().positions()).isEqualTo(Map.of(2, 0L));
        assertThat(engine.journal().unfinished()).isZero();
    }

    /** It dies before it takes the message, so its queue refuses it. */
    @Test
    void aShardThatDiesMeanwhileIsLeftOut() {
        DecisionEngine engine = engine(64, 1_024);
        int payerShard = engine.shards().shardOf(KeyHashing.user("U1"));
        assertThat(engine.outcomes().begin(outcome(EventType.FAILED, "U1", "P1", T0, 0)))
                .isTrue();
        doomedShard = payerShard;
        engine.shards()
                .shard(payerShard)
                .offer(new io.github.airajena.prahari.core.shard.ShardRequest(1, rules.counterLayout())
                        .event(T0, io.github.airajena.prahari.core.Checkpoint.PAYMENT, 1, 1));
        engine.shards().shard(payerShard).step();
        while (!engine.outcomes().step()) {
            for (int i = 0; i < 4; i++) {
                engine.shards().shard(i).step();
            }
        }
        OutcomeRecord record = (OutcomeRecord) drainAll(engine).getFirst();
        assertThat(record.shardTouches()).extracting(ShardTouch::shardId).doesNotContain(payerShard);
    }

    @Test
    void everyPartOfASplitPayeeLearnsOfAnOutcome() {
        DecisionEngine engine = engine(64, 1_024);
        count(engine, outcome(EventType.FAILED, "U1", "GIANT", T0, 0));
        count(engine, outcome(EventType.FAILED, "U2", "GIANT", T0, 1));
        while (engine.mergeSplitPayees()) {
            runShards(engine);
        }
        drain(engine);
        for (int i = 10; i < 30; i++) {
            assertThat(reasons(engine, "U" + i, "GIANT")).containsExactly("PAYEE_FAILS");
        }
    }

    /** Nobody knows whether the dead shard counted it. The others must not know more than the journal does. */
    @Test
    void theOtherPartsHearNothingFromAPartThatDied() {
        PaymentOutcome outcome = outcome(EventType.FAILED, "U1", "GIANT", T0, 0);
        DecisionEngine healthy = engine(64, 1_024);
        count(healthy, outcome);
        int part = ((OutcomeRecord) drainAll(healthy).getFirst())
                .shardTouches().stream()
                        .filter(t -> t.keys().stream().anyMatch(k -> k.entity() == EntityType.PAYEE))
                        .findFirst()
                        .orElseThrow()
                        .shardId();
        assertThat(healthy.mergeSplitPayees()).isTrue();

        DecisionEngine engine = engine(64, 1_024);
        doomedShard = part;
        assertThat(engine.outcomes().begin(outcome)).isTrue();
        while (!engine.outcomes().step()) {
            for (int i = 0; i < 4; i++) {
                engine.shards().shard(i).step();
            }
        }
        assertThat(engine.mergeSplitPayees()).isFalse();
    }
}
