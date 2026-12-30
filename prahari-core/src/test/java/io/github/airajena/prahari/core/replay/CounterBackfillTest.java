package io.github.airajena.prahari.core.replay;

import static io.github.airajena.prahari.core.decision.Engines.PATIENT;
import static io.github.airajena.prahari.core.decision.Engines.T0;
import static io.github.airajena.prahari.core.decision.Engines.addPayee;
import static io.github.airajena.prahari.core.decision.Engines.live;
import static io.github.airajena.prahari.core.decision.Engines.payment;
import static io.github.airajena.prahari.core.decision.Engines.rule;
import static io.github.airajena.prahari.core.decision.Engines.rules;
import static io.github.airajena.prahari.core.decision.Engines.runShards;
import static io.github.airajena.prahari.core.decision.Engines.step;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.CounterTable;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import io.github.airajena.prahari.core.counter.KeyHistory;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.Engines;
import io.github.airajena.prahari.core.decision.PaymentOutcome;
import io.github.airajena.prahari.core.decision.Sequencer;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.journal.JournaledEvent;
import io.github.airajena.prahari.core.journal.TestJournal;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.shard.CounterLayout;
import io.github.airajena.prahari.core.shard.ShardGroup;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * TS-17f: after a backfill, new counters have the values that they would have if they had always been kept. Two
 * engines get the same traffic. One begins with the counters late and is backfilled, the other had them all along.
 */
class CounterBackfillTest {

    private static final int USERS = 40;
    private static final int PAYEES = 8;

    /** Every kind, entity and window, and all types of events. */
    private static final String NEW_COUNTERS = """
            count(user, 24h) + count(device, 24h) + count(payee, 1m) + distinct_payers(payee, 24h)
                + pair_count(user, payee, 24h) + failed_count(user, 24h) + chargeback_count(payee, 24h)
                + failed_count(device, 1h) >= 1
            || sum(user, 1h) + sum(payee, 24h) + success_sum(payee, 24h) > 1""";

    private static final RuleSet BEFORE = rules(1, PATIENT, live("OLD", "count(user, 1m) >= 3", RuleAction.REVIEW));
    private static final RuleSet AFTER = rules(
            2,
            PATIENT,
            live("OLD", "count(user, 1m) >= 3", RuleAction.REVIEW),
            live("NEW", NEW_COUNTERS, RuleAction.REVIEW),
            rule("NEW_SPREE", Checkpoint.ADD_PAYEE, "count(user, 24h) >= 3", RuleAction.REVIEW, RuleMode.LIVE));
    private static final RuleSetHistory HISTORY = RuleSetHistory.of(BEFORE, AFTER);

    @TempDir
    Path dir;

    private final Engines.ManualClock clock = new Engines.ManualClock();
    private final Random random = new Random(17);
    private long nanos = 1;
    private int requests;
    private long outcomes;

    /** One engine with its journal. */
    private final class Side {
        final DecisionEngine engine;
        final TestJournal journal;

        Side(String name, RuleSet rules, Set<String> split) throws IOException {
            engine = new DecisionEngine(
                    new EngineConfig(4, QueueType.DEFAULT, 256, 1_024, split),
                    rules,
                    ProfileSet.EMPTY,
                    new Sequencer(clock, 0),
                    FaultHooks.NONE);
            journal = new TestJournal(engine.journal(), dir.resolve(name), 4, 1, () -> nanos);
        }

        void outcome(PaymentOutcome outcome) {
            assertThat(engine.outcomes().begin(outcome)).isTrue();
            while (!engine.outcomes().step()) {
                runShards(engine);
            }
        }

        /** Until every part of a split payee knows everything, and the disk has all records. */
        void settle() {
            while (engine.mergeSplitPayees()) {
                runShards(engine);
            }
            while (engine.journal().size() > 0 || journal.step()) {
                journal.step();
            }
            nanos += 1_000_000_000L;
            journal.step();
        }

        CounterBackfill backfill() throws IOException {
            settle();
            CounterBackfill backfill = new CounterBackfill(HISTORY, newCounters(), engine::payeeKeys);
            new JournalReader(journal.dir()).read(backfill);
            backfill.finish();
            return backfill;
        }

        List<KeyHistory> missing() throws IOException {
            List<KeyHistory> all = new ArrayList<>();
            backfill().forEachMissing(all::add);
            return all;
        }

        void add(KeyHistory missed) {
            assertThat(engine.histories().begin(missed)).isTrue();
            while (!engine.histories().step()) {
                runShards(engine);
            }
            settle();
        }

        /** What a payment would read now, and what a replay of the journal says it would. */
        List<String> values() throws IOException {
            settle();
            List<String> live = read(engine.shards());
            CounterReplay replay = new CounterReplay(HISTORY, CounterReplay.Listener.NONE);
            new JournalReader(journal.dir()).read(replay);
            replay.finish();
            assertSame("a replay of the journal gives the live counters", read(replay.shards()), live);
            return live;
        }

        /** Reads with an event that changes nothing: successes are only summed up, and its amount is 0. */
        private List<String> read(ShardGroup shards) {
            List<String> values = new ArrayList<>();
            CounterLayout layout = new CounterLayout(newCounters());
            for (int i = 0; i < USERS; i++) {
                DecisionRequest any = payment("x", "U" + i, "P" + i % PAYEES, 1);
                read(shards, layout, EntityType.USER, any.keyHash(EntityType.USER), values);
                read(shards, layout, EntityType.DEVICE, any.keyHash(EntityType.DEVICE), values);
                read(shards, layout, EntityType.PAIR, any.keyHash(EntityType.PAIR), values);
            }
            for (int i = 0; i < PAYEES; i++) {
                for (long key : engine.payeeKeys("P" + i)) {
                    read(shards, layout, EntityType.PAYEE, key, values);
                }
            }
            return values;
        }

        private void read(ShardGroup shards, CounterLayout layout, EntityType entity, long key, List<String> out) {
            CounterTable table = shards.table(entity, key);
            List<CounterSpec> specs = layout.specsFor(entity);
            long[] values = new long[table.specs().size()];
            long saturated =
                    table.readAndAdd(key, clock.nowMicros(), EventType.SUCCESS, 0, 0, KeyHashing.user("X"), values);
            for (CounterSpec spec : specs) {
                int at = table.specs().indexOf(spec);
                out.add(spec + " of " + key + " = " + values[at] + ((saturated & 1L << at) != 0 ? " saturated" : ""));
            }
        }
    }

    private static void assertSame(String when, List<String> values, List<String> expected) {
        List<String> wrong = new ArrayList<>();
        for (int i = 0; i < expected.size(); i++) {
            if (!values.get(i).equals(expected.get(i))) {
                wrong.add(values.get(i) + " instead of " + expected.get(i));
            }
        }
        assertThat(wrong).as(when).isEmpty();
    }

    private static List<CounterSpec> newCounters() {
        Set<CounterSpec> old = new HashSet<>(BEFORE.counterLayout().specs());
        return AFTER.counterLayout().specs().stream()
                .filter(spec -> !old.contains(spec))
                .toList();
    }

    private void traffic(int count, Side... sides) {
        for (int i = 0; i < count; i++) {
            String user = "U" + random.nextInt(USERS);
            String payee = "P" + random.nextInt(PAYEES);
            String id = "r" + requests++;
            DecisionRequest request = random.nextInt(6) == 0
                    ? addPayee(id, user, payee)
                    : payment(id, user, payee, 100 * (1 + random.nextInt(500)));
            EventType type = EventType.values()[random.nextInt(EventType.values().length)];
            long late = random.nextLong(Duration.ofHours(30).toNanos() / 1_000);
            for (Side side : sides) {
                step(side.engine, request);
                if (type.isOutcome()) {
                    side.outcome(new PaymentOutcome(
                            type,
                            id,
                            user,
                            request.deviceId(),
                            payee,
                            request.amountPaise(),
                            clock.nowMicros() - late,
                            0,
                            outcomes));
                }
                if (random.nextInt(4) == 0) {
                    side.engine.mergeSplitPayees();
                    runShards(side.engine);
                }
                side.settle();
            }
            outcomes += type.isOutcome() ? 1 : 0;
            clock.advance(Duration.ofSeconds(random.nextInt(200)));
        }
    }

    private void backfillEqualsAlwaysKept(Set<String> split) throws IOException {
        Side late = new Side("late", BEFORE, split);
        Side always = new Side("always", AFTER, split);
        traffic(1_200, late, always); // some 33 hours, so the first ones are out of every window
        late.engine.publish(AFTER);
        traffic(60, late, always);
        assertThat(late.values()).as("without a backfill").isNotEqualTo(always.values());

        List<KeyHistory> missing = late.missing();
        traffic(20, late, always); // goes on while the backfill is under way
        missing.forEach(late::add);
        assertSame("after the backfill", late.values(), always.values());

        assertThat(late.missing()).as("a second backfill finds nothing").isEmpty();
        clock.advance(Duration.ofHours(5));
        traffic(20, late, always);
        assertSame("some hours later", late.values(), always.values());
    }

    @Test
    void newCountersGetTheValuesTheyWouldHaveHad() throws IOException {
        backfillEqualsAlwaysKept(Set.of());
    }

    @Test
    void everyPartOfASplitPayeeGetsTheSumsOfThePayee() throws IOException {
        backfillEqualsAlwaysKept(Set.of("P0", "P1"));
    }

    @Test
    void aBackfillThatStoppedHalfWayIsContinuedByTheNextOne() throws IOException {
        Side late = new Side("late", BEFORE, Set.of("P0"));
        Side always = new Side("always", AFTER, Set.of("P0"));
        traffic(300, late, always);
        late.engine.publish(AFTER);
        traffic(30, late, always);

        List<KeyHistory> missing = late.missing();
        missing.subList(0, missing.size() / 2).forEach(late::add);
        traffic(30, late, always);

        List<KeyHistory> rest = late.missing();
        assertThat(rest).hasSizeLessThan(missing.size());
        rest.forEach(late::add);
        assertSame("after the backfill", late.values(), always.values());
        assertThat(late.missing()).isEmpty();
    }

    /** After a failed write, the journal writer writes everything that it is not sure about again. */
    @Test
    void aRecordThatIsInTheJournalTwiceCountsOnce() throws IOException {
        Side late = new Side("late", BEFORE, Set.of("P0"));
        traffic(100, late);
        late.engine.publish(AFTER);
        traffic(20, late);
        List<KeyHistory> missing = late.missing();

        CounterBackfill backfill = new CounterBackfill(HISTORY, newCounters(), late.engine::payeeKeys);
        new JournalReader(late.journal.dir()).read(new JournalReader.Visitor() {
            @Override
            public void segment(String file, long bootId, int shardCount) {
                backfill.segment(file, bootId, shardCount);
            }

            @Override
            public void decision(JournaledDecision decision) {
                other(decision);
            }

            @Override
            public void other(JournaledEvent event) {
                backfill.other(event);
                backfill.other(event);
            }
        });
        backfill.finish();
        List<KeyHistory> again = new ArrayList<>();
        backfill.forEachMissing(again::add);
        assertThat(missing).isNotEmpty();
        assertThat(again).containsExactlyInAnyOrderElementsOf(missing);
    }

    /** A back-test counts everything itself, so a backfill in the journal must not count again. */
    @Test
    void aBacktestDoesNotCountABackfill() throws IOException {
        Side late = new Side("late", BEFORE, Set.of());
        Side always = new Side("always", AFTER, Set.of());
        traffic(100, late, always);
        late.engine.publish(AFTER);
        List<KeyHistory> missing = late.missing();
        assertThat(missing).isNotEmpty();
        missing.forEach(late::add);
        traffic(50, late, always);
        assertThat(backtestValues(late)).hasSize(150).isEqualTo(backtestValues(always));
    }

    private static List<List<Long>> backtestValues(Side side) throws IOException {
        side.settle();
        List<List<Long>> values = new ArrayList<>();
        NeverLiveCounters counters = new NeverLiveCounters(
                newCounters(),
                (_, now) -> values.add(newCounters().stream().map(now::value).toList()));
        new JournalReader(side.journal.dir()).read(counters);
        counters.finish();
        return values;
    }

    /** Between the two rule sets that have the counter, there was one without it. */
    @Test
    void aCounterThatWasDroppedAndCameBackIsNew() throws IOException {
        Side late = new Side("late", AFTER, Set.of());
        Side always = new Side("always", AFTER, Set.of());
        traffic(200, late, always);
        late.engine.publish(rules(3, PATIENT, live("OLD", "count(user, 1m) >= 3", RuleAction.REVIEW)));
        traffic(100, late, always);
        RuleSet again = rules(
                4,
                PATIENT,
                live("OLD", "count(user, 1m) >= 3", RuleAction.REVIEW),
                live("NEW", NEW_COUNTERS, RuleAction.REVIEW),
                rule("NEW_SPREE", Checkpoint.ADD_PAYEE, "count(user, 24h) >= 3", RuleAction.REVIEW, RuleMode.LIVE));
        late.engine.publish(again);
        traffic(100, late, always);
        late.settle();

        CounterBackfill backfill = new CounterBackfill(
                RuleSetHistory.of(
                        AFTER, rules(3, PATIENT, live("OLD", "count(user, 1m) >= 3", RuleAction.REVIEW)), again),
                newCounters(),
                late.engine::payeeKeys);
        new JournalReader(late.journal.dir()).read(backfill);
        backfill.finish();
        assertThat(backfill.events()).isGreaterThanOrEqualTo(400);
        backfill.forEachMissing(late::add);
        assertSame("after the backfill", late.read(late.engine.shards()), always.read(always.engine.shards()));
    }

    /** The payee has more payers than a counter remembers. Then it does not matter who they are. */
    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void aPayeeWithTooManyPayersIsSaturatedAfterwards(int alreadyCounted) {
        CounterSpec payers = newCounters().stream()
                .filter(s -> s.function().equals("distinct_payers"))
                .findFirst()
                .orElseThrow();
        CounterTable all = new CounterTable(EntityType.PAYEE, List.of(payers), 1, 1_200);
        CounterTable counted = new CounterTable(EntityType.PAYEE, List.of(payers), 1, 1_200);
        for (int payer = 1; payer <= 1_500; payer++) {
            all.add(7, T0 + payer, EventType.PAYMENT, 100, payer);
            if (payer > 1_500 - alreadyCounted) {
                counted.add(7, T0 + payer, EventType.PAYMENT, 100, payer);
            }
        }
        List<KeyHistory> missing = new ArrayList<>();
        all.forEachMissing(_ -> counted, T0 + 1_500, missing::add);
        assertThat(missing)
                .hasSizeGreaterThan(2)
                .allSatisfy(m -> assertThat(m.cells()).hasSizeLessThanOrEqualTo(KeyHistory.MAX_CELLS));
        missing.forEach(counted::add);

        long[] value = new long[1];
        assertThat(counted.readAndAdd(7, T0 + 2_000, EventType.PAYMENT, 100, 1, value))
                .as("saturated")
                .isEqualTo(1);
        long day = Duration.ofDays(1).toNanos() / 1_000;
        assertThat(counted.readAndAdd(7, T0 + 2_000 + day, EventType.PAYMENT, 100, 1, value))
                .as("not for longer than the window")
                .isZero();
    }

    /** A payment that was still decided with the old rules can come after one with the new rules. */
    @Test
    void aPayerWhoIsCountedButPaidAgainLaterIsMissing() {
        CounterSpec payers = newCounters().stream()
                .filter(s -> s.function().equals("distinct_payers"))
                .findFirst()
                .orElseThrow();
        CounterTable all = new CounterTable(EntityType.PAYEE, List.of(payers), 1, 1_200);
        CounterTable counted = new CounterTable(EntityType.PAYEE, List.of(payers), 1, 1_200);
        long later = T0 + Duration.ofHours(5).toNanos() / 1_000;
        all.add(7, T0, EventType.PAYMENT, 100, 5);
        counted.add(7, T0, EventType.PAYMENT, 100, 5);
        all.add(7, later, EventType.PAYMENT, 100, 5);

        List<KeyHistory> missing = new ArrayList<>();
        all.forEachMissing(_ -> counted, later, missing::add);
        assertThat(missing).hasSize(1);
        counted.add(missing.getFirst());

        long[] values = new long[1];
        long firstIsOver = T0 + Duration.ofHours(27).toNanos() / 1_000;
        counted.readAndAdd(7, firstIsOver, EventType.SUCCESS, 0, 0, 5, values);
        assertThat(values).containsExactly(1);
    }

    /** The counter was dropped again, or is too young to have the bucket. */
    @Test
    void whatDoesNotFitAnyMoreIsLeftOut() {
        CounterSpec minute = new CounterSpec(
                EntityType.USER,
                io.github.airajena.prahari.core.counter.CounterKind.COUNT,
                io.github.airajena.prahari.core.counter.Window.ONE_MINUTE,
                EventType.PAYMENT);
        CounterTable table = new CounterTable(EntityType.USER, List.of(minute), 1);
        table.add(7, T0 + 600_000_000, EventType.PAYMENT, 100, 1);
        long bucket = minute.window().bucketOf(T0);
        table.add(new KeyHistory(minute, 7, T0, List.of(new KeyHistory.Cell(bucket, 5))));
        table.add(new KeyHistory(newCounters().getFirst(), 7, T0, List.of(new KeyHistory.Cell(bucket, 5))));
        long[] value = new long[1];
        table.readAndAdd(7, T0 + 600_000_000, EventType.PAYMENT, 100, 1, value);
        assertThat(value[0]).isEqualTo(1);
        assertThat(table.outOfWindowDrops()).as("not an event that came late").isZero();
    }

    /** A shard that has seen nothing since the publish has no such counter yet. It gets it with the history. */
    @Test
    void aShardWithoutTrafficSinceThePublishIsFilledToo() throws IOException {
        Side late = new Side("late", BEFORE, Set.of());
        step(late.engine, payment("r", "U1", "P1", 500));
        late.engine.publish(AFTER);
        List<KeyHistory> missing = late.missing();
        assertThat(missing).isNotEmpty();
        missing.forEach(late::add);
        assertThat(late.missing()).isEmpty();
        CounterTable users = late.engine.shards().table(EntityType.USER, KeyHashing.user("U1"));
        assertThat(users.specs()).containsAll(new CounterLayout(newCounters()).specsFor(EntityType.USER));
    }

    @Test
    void theMessageOfAHistoryCanBeUsedAgainForAnEvent() {
        ShardRequest message = new ShardRequest(1, new CounterLayout(newCounters()), false)
                .history(new KeyHistory(newCounters().getFirst(), 7, T0, List.of()));
        assertThat(message.type()).isEqualTo(newCounters().getFirst().event());
        message.event(T0, Checkpoint.PAYMENT, 100, 1);
        assertThat(message.count()).isEqualTo(1);
    }
}
