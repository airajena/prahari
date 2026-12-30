package io.github.airajena.prahari.core.decision;

import static io.github.airajena.prahari.core.decision.Engines.PATIENT;
import static io.github.airajena.prahari.core.decision.Engines.drain;
import static io.github.airajena.prahari.core.decision.Engines.drainAll;
import static io.github.airajena.prahari.core.decision.Engines.live;
import static io.github.airajena.prahari.core.decision.Engines.payment;
import static io.github.airajena.prahari.core.decision.Engines.rules;
import static io.github.airajena.prahari.core.decision.Engines.runShards;
import static io.github.airajena.prahari.core.decision.Engines.step;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import io.github.airajena.prahari.core.counter.Window;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.rule.Fact;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** A payee with too many payments for one shard (FR-57), on one thread. */
class SplitPayeesTest {

    private static final CounterSpec COUNT =
            new CounterSpec(EntityType.PAYEE, CounterKind.COUNT, Window.ONE_HOUR, Checkpoint.PAYMENT);
    private static final CounterSpec SUM =
            new CounterSpec(EntityType.PAYEE, CounterKind.SUM, Window.ONE_HOUR, Checkpoint.PAYMENT);
    private static final CounterSpec PAYERS =
            new CounterSpec(EntityType.PAYEE, CounterKind.DISTINCT, Window.ONE_HOUR, Checkpoint.PAYMENT);

    private final RuleSet rules = rules(
            1,
            PATIENT,
            live(
                    "PAYEE",
                    "count(payee, 1h) >= 0 && sum(payee, 1h) > 1000000 && distinct_payers(payee, 1h) >= 3"
                            + " && !saturated(payee, 1h)",
                    RuleAction.REVIEW));
    private final Engines.ManualClock clock = new Engines.ManualClock();

    private DecisionEngine engine(int shardQueue, int journalQueue, FaultHooks hooks) {
        return new DecisionEngine(
                new EngineConfig(4, QueueType.DEFAULT, shardQueue, journalQueue, Set.of("GIANT")),
                rules,
                ProfileSet.EMPTY,
                new Sequencer(clock, 0),
                hooks);
    }

    private long fact(DecisionRecord record, CounterSpec spec) {
        return record.facts().getLong(rules.slots().slotOf(new Fact.Counter(spec)));
    }

    private static void mergeAll(DecisionEngine engine) {
        while (engine.mergeSplitPayees()) {
            runShards(engine);
        }
    }

    @Test
    void everyPartIsOnItsOwnShardAndUnlikeAnyOtherKey() {
        Set<Long> hashes = new HashSet<>();
        for (String payee : List.of("GIANT", "GIANT2")) {
            hashes.add(KeyHashing.payee(payee));
            for (int part = 0; part < 12; part++) {
                long hash = KeyHashing.payeePart(payee, part, 12);
                assertThat(KeyHashing.shardOf(hash, 12)).isEqualTo(part);
                assertThat(hash).isEqualTo(KeyHashing.payeePart(payee, part, 12));
                hashes.add(hash);
            }
        }
        assertThat(hashes).hasSize(2 * 13);
    }

    @Test
    void paymentsSpreadOverAllShardsButEveryPartSoonKnowsAll() {
        DecisionEngine engine = engine(64, 1_024, FaultHooks.NONE);
        for (int i = 0; i < 40; i++) {
            step(engine, payment("r" + i, "U" + i, "GIANT", 100));
        }
        Set<Integer> shards = new HashSet<>();
        drain(engine)
                .forEach(r -> r.shardTouches()
                        .forEach(t -> t.keys().stream()
                                .filter(k -> k.entity() == EntityType.PAYEE)
                                .forEach(k -> shards.add(t.shardId()))));
        assertThat(shards).containsExactlyInAnyOrder(0, 1, 2, 3);

        mergeAll(engine);
        assertThat(drainAll(engine)).hasSize(4).allSatisfy(r -> assertThat(r).isInstanceOf(PayeeMergeRecord.class));
        assertThat(engine.mergeSplitPayees()).as("nothing is merged twice").isFalse();

        // Different payers ask different parts. Each part knows all payments before, except those not merged yet.
        for (int i = 0; i < 40; i++) {
            step(engine, payment("s" + i, "V" + i, "GIANT", 100));
            DecisionRecord record = drain(engine).getFirst();
            assertThat(fact(record, COUNT)).isEqualTo(40 + i);
            assertThat(fact(record, SUM)).isEqualTo((40 + i) * 100);
            mergeAll(engine);
        }
    }

    @Test
    void payersOfASplitPayeeAreNotCountedButReadAsSaturated() {
        DecisionEngine engine = engine(64, 1_024, FaultHooks.NONE);
        for (int i = 0; i < 5; i++) {
            assertThat(step(engine, payment("r" + i, "U" + i, "GIANT", 100_000_000))
                            .action())
                    .isEqualTo(DecisionAction.ALLOW);
            mergeAll(engine);
            step(engine, payment("n" + i, "U" + i, "NORMAL", 100_000_000));
        }
        assertThat(step(engine, payment("last", "U9", "NORMAL", 100)).action())
                .as("an ordinary payee")
                .isEqualTo(DecisionAction.REVIEW);
        assertThat(step(engine, payment("last2", "U9", "GIANT", 100)).action())
                .as("a rule that skips saturated payees")
                .isEqualTo(DecisionAction.ALLOW);
        DecisionRecord record = drain(engine).getLast();
        assertThat(record.facts().getBool(rules.slots().slotOf(new Fact.Saturated(PAYERS))))
                .isTrue();
        assertThat(fact(record, COUNT)).isEqualTo(5);
    }

    @Test
    void aMergeHasTheTimeOfItsNewestPayment() {
        DecisionEngine engine = engine(64, 1_024, FaultHooks.NONE);
        step(engine, payment("r0", "U0", "GIANT", 100));
        clock.advance(Duration.ofSeconds(2));
        long newest = clock.nowMicros();
        step(engine, payment("r1", "U0", "GIANT", 100));
        drain(engine);
        mergeAll(engine);
        assertThat(drainAll(engine)).hasSize(3).allSatisfy(r -> {
            PayeeMergeRecord merge = (PayeeMergeRecord) r;
            assertThat(merge.count()).isEqualTo(2);
            assertThat(merge.eventMicros()).isEqualTo(newest);
        });
    }

    @Test
    void mergedPaymentsKeepTheirPlaceInTheWindow() {
        DecisionEngine engine = engine(64, 1_024, FaultHooks.NONE);
        for (int i = 0; i < 20; i++) {
            step(engine, payment("r" + i, "U" + i, "GIANT", 100));
        }
        clock.advance(Duration.ofMinutes(50));
        step(engine, payment("later", "U0", "GIANT", 100));
        mergeAll(engine); // only now, 50 minutes late
        clock.advance(Duration.ofMinutes(20));
        drainAll(engine);
        for (int i = 0; i < 8; i++) {
            step(engine, payment("s" + i, "V" + i, "GIANT", 100));
        }
        assertThat(drain(engine)).allSatisfy(r -> assertThat(fact(r, COUNT)).isBetween(1L, 8L));
    }

    @Test
    void whatAFullShardRefusesIsToldLater() {
        DecisionEngine engine = engine(2, 1_024, FaultHooks.NONE);
        for (int i = 0; i < 20; i++) {
            step(engine, payment("r" + i, "U" + i, "GIANT", 100));
        }
        for (int i = 0; i < 4; i++) {
            while (engine.shards()
                    .shard(i)
                    .offer(new ShardRequest(1, rules.counterLayout())
                            .event(clock.nowMicros(), Checkpoint.PAYMENT, 1, 1))) {}
        }
        assertThat(engine.mergeSplitPayees()).isTrue();
        assertThat(engine.journal().unfinished()).as("no place kept for them").isZero();
        runShards(engine);
        mergeAll(engine);
        drainAll(engine);
        for (int i = 0; i < 8; i++) {
            step(engine, payment("s" + i, "V" + i, "GIANT", 100));
            assertThat(fact(drain(engine).getLast(), COUNT)).isEqualTo(20 + i);
            mergeAll(engine);
            drainAll(engine);
        }
    }

    @Test
    void nothingIsLostWhenAQueueIsFullOrAMessageFails() {
        int[] failures = {0};
        DecisionEngine engine = engine(2, 2, new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                if (failures[0] > 0) {
                    failures[0]--;
                    throw new IllegalStateException("injected, before any counter changed");
                }
            }
        });
        for (int i = 0; i < 20; i++) {
            step(engine, payment("r" + i, "U" + i, "GIANT", 100));
            drainAll(engine);
        }
        failures[0] = 3;
        while (engine.mergeSplitPayees()) { // the journal has room for 2 of the 4 parts
            runShards(engine);
            drainAll(engine);
        }
        for (int i = 0; i < 20; i++) {
            step(engine, payment("s" + i, "V" + i, "GIANT", 100));
            assertThat(fact(drain(engine).getLast(), COUNT)).isEqualTo(20 + i);
            while (engine.mergeSplitPayees()) {
                runShards(engine);
                drainAll(engine);
            }
        }
        assertThat(engine.journal().unfinished()).isZero();
    }
}
