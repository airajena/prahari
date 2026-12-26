package io.github.airajena.prahari.core.replay;

import static io.github.airajena.prahari.core.decision.Engines.PATIENT;
import static io.github.airajena.prahari.core.decision.Engines.drain;
import static io.github.airajena.prahari.core.decision.Engines.live;
import static io.github.airajena.prahari.core.decision.Engines.payment;
import static io.github.airajena.prahari.core.decision.Engines.rules;
import static io.github.airajena.prahari.core.decision.Engines.runShards;
import static io.github.airajena.prahari.core.decision.Engines.step;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.Engines;
import io.github.airajena.prahari.core.decision.PendingDecision;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.replay.CounterReplay.Gap;
import io.github.airajena.prahari.core.replay.CounterReplay.GapCause;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Small, direct cases for recompute (06 §3.10). The big random ones are in {@link DeterminismTest}. */
class CounterReplayTest {

    private static final RuleSet COUNT_PAYEE =
            rules(1, PATIENT, live("BUSY", "count(payee, 1h) >= 1", RuleAction.REVIEW));

    private final Engines.ManualClock clock = new Engines.ManualClock();
    private final DecisionEngine engine = Engines.engine(COUNT_PAYEE, clock);

    /** One value a replay rebuilt. */
    private record Rebuilt(long sequence, long count, boolean exact) {}

    private final List<Rebuilt> rebuilt = new ArrayList<>();
    private final List<Gap> gaps = new ArrayList<>();
    private RuleSetHistory history = RuleSetHistory.of(COUNT_PAYEE);

    private CounterReplay replay() {
        rebuilt.clear();
        gaps.clear();
        return new CounterReplay(history, new CounterReplay.Listener() {
            @Override
            public boolean readsCounters() {
                return true;
            }

            @Override
            public void applied(
                    JournaledDecision d,
                    io.github.airajena.prahari.core.decision.ActiveRules rules,
                    io.github.airajena.prahari.core.shard.ShardRequest reply,
                    boolean exact) {
                rebuilt.add(new Rebuilt(d.sequence(), reply.value(0, 0), exact));
            }

            @Override
            public void gap(Gap gap) {
                gaps.add(gap);
            }
        });
    }

    private static List<JournaledDecision> journaled(DecisionEngine engine) {
        return drain(engine).stream().map(JournaledDecision::of).toList();
    }

    private static List<Long> liveCounts(List<JournaledDecision> decisions) {
        return decisions.stream().map(d -> d.facts().getFirst().value()).toList();
    }

    /**
     * The race from ADR-007. A arrives first, but B's message reaches the shard first. So A counted B, and
     * B did not count A. Global order says the opposite.
     */
    @Test
    void theOrderInTheShardWinsOverTheOrderOfArrival() {
        PendingDecision a = engine.begin(payment("A", "U1", "P9", 100));
        PendingDecision b = engine.begin(payment("B", "U2", "P9", 100));
        assertThat(a.reserve() && b.reserve()).isTrue();
        assertThat(b.scatter() && a.scatter()).isTrue();
        runShards(engine);
        for (PendingDecision p : List.of(a, b)) {
            assertThat(p.gather(System.nanoTime())).isTrue();
            p.decide();
            p.record();
        }
        List<JournaledDecision> journal = journaled(engine);
        assertThat(liveCounts(journal)).as("A saw B, B saw nobody").containsExactly(1L, 0L);

        CounterReplay inShardOrder = replay();
        inShardOrder.segment("f", 1, 4);
        journal.forEach(inShardOrder::decision);
        inShardOrder.finish();
        assertThat(rebuilt)
                .containsExactlyInAnyOrder(
                        new Rebuilt(journal.get(0).sequence(), 1, true),
                        new Rebuilt(journal.get(1).sequence(), 0, true));

        CounterSpec spec = COUNT_PAYEE.counterLayout().specs().getFirst();
        List<Long> inGlobalOrder = new ArrayList<>();
        NeverLiveCounters global =
                new NeverLiveCounters(List.of(spec), (d, counters) -> inGlobalOrder.add(counters.value(spec)));
        journal.forEach(global::decision);
        global.finish();
        assertThat(inGlobalOrder).as("the wrong way round").containsExactly(0L, 1L);
    }

    private List<JournaledDecision> payments(int count, Duration apart) {
        for (int i = 0; i < count; i++) {
            step(engine, payment("r" + i, "U" + i, "P9", 100));
            clock.advance(apart);
        }
        return journaled(engine);
    }

    private CounterReplay replayWithout(List<JournaledDecision> journal, int missing) {
        CounterReplay replay = replay();
        replay.segment("f", 1, 4);
        for (int i = 0; i < journal.size(); i++) {
            if (i != missing) {
                replay.decision(journal.get(i));
            }
        }
        replay.finish();
        return replay;
    }

    @Test
    void recordsMayComeInAnyOrderWithinTheHorizon() {
        List<JournaledDecision> journal = payments(6, Duration.ofSeconds(1));
        replayWithout(journal.reversed(), -1);
        assertThat(rebuilt).extracting(Rebuilt::count).containsExactly(0L, 1L, 2L, 3L, 4L, 5L);
        assertThat(gaps).isEmpty();
    }

    @Test
    void aRecordLostJustBeforeACrashIsReportedAndLaterValuesAreNotCalledExact() {
        List<JournaledDecision> journal = payments(5, Duration.ofSeconds(1));
        replayWithout(journal, 2);
        int shard = journal.getFirst().shardTouches().getFirst().shardId();
        assertThat(gaps).containsExactly(new Gap(GapCause.CRASH, shard, 3, 1));
        assertThat(rebuilt).extracting(Rebuilt::exact).containsExactly(true, true, false, false);
        assertThat(rebuilt).extracting(Rebuilt::count).containsExactly(0L, 1L, 2L, 3L);
    }

    /** Found by simulation seed 0x5E7ACE9EE8AF. */
    @Test
    void theFirstEventOfABootCanBeLostTooAndIsNoticed() {
        List<JournaledDecision> journal = payments(4, Duration.ofSeconds(1));
        CounterReplay replay = replay();
        replay.segment("f1", 1, 4);
        replay.decision(journal.get(0));
        replay.segment("f2", 2, 4);
        replay.decision(journal.get(2));
        replay.decision(journal.get(3));
        replay.finish();
        int shard = journal.getFirst().shardTouches().getFirst().shardId();
        assertThat(gaps).containsExactly(new Gap(GapCause.CRASH, shard, 2, 1));
        assertThat(rebuilt).extracting(Rebuilt::exact).containsExactly(true, false, false);
    }

    @Test
    void aRecordLostInTheMiddleIsGivenUpAfterFifteenSeconds() {
        List<JournaledDecision> journal = payments(60, Duration.ofSeconds(1));
        CounterReplay replay = replay();
        replay.segment("f", 1, 4);
        for (int i = 0; i < 60; i++) {
            if (i != 30) {
                replay.decision(journal.get(i));
            }
            // nothing is applied past the hole until the horizon has passed
            if (i > 30 && i <= 46) {
                assertThat(rebuilt).hasSize(30);
            }
        }
        assertThat(rebuilt).hasSize(59);
        replay.finish();
        int shard = journal.getFirst().shardTouches().getFirst().shardId();
        assertThat(gaps).containsExactly(new Gap(GapCause.DAMAGE, shard, 31, 1));
        assertThat(rebuilt.subList(0, 30)).allMatch(Rebuilt::exact);
        assertThat(rebuilt.subList(30, 59)).noneMatch(Rebuilt::exact);
    }

    @Test
    void aRecordWrittenTwiceCountsOnce() {
        List<JournaledDecision> journal = payments(40, Duration.ofSeconds(1));
        CounterReplay replay = replay();
        replay.segment("f", 1, 4);
        for (JournaledDecision d : journal) {
            replay.decision(d);
            replay.decision(d);
        }
        replay.finish();
        assertThat(rebuilt).hasSize(40).allMatch(Rebuilt::exact);
        assertThat(rebuilt.getLast().count()).isEqualTo(39);
        assertThat(replay.duplicates()).isEqualTo(40);
        assertThat(gaps).isEmpty();
    }

    /** FM-REC-4: the database was restored from a backup that does not have version 2. */
    @Test
    void anUnknownRuleSetIsReplacedByTheNearestOlderOne() {
        step(engine, payment("r1", "U1", "P9", 100));
        clock.advance(Duration.ofMinutes(1));
        engine.publish(rules(
                2,
                PATIENT,
                live("BUSY", "count(payee, 1h) >= 1", RuleAction.REVIEW),
                live("NEW", "count(user, 1h) >= 1", RuleAction.REVIEW)));
        step(engine, payment("r2", "U1", "P9", 100));
        CounterReplay replay = replayWithout(journaled(engine), -1);
        assertThat(replay.unknownRuleSets()).isPositive();
        assertThat(rebuilt).extracting(Rebuilt::exact).containsOnlyOnce(true);
        assertThat(rebuilt.getLast().count())
                .as("the counter version 1 knows goes on")
                .isEqualTo(1);
    }

    /**
     * Version 2 drops a counter, version 3 brings it back. A shard that got no message in between never saw
     * it go, so it kept counting. Another one starts from zero. Replay must repeat both.
     */
    @Test
    void aCounterThatComesBackIsRebuiltAsEachShardSawIt() {
        RuleSet without = rules(2, PATIENT, live("USER", "count(user, 1h) >= 100", RuleAction.REVIEW));
        RuleSet back = rules(3, PATIENT, live("BUSY", "count(payee, 1h) >= 1", RuleAction.REVIEW));
        history = RuleSetHistory.of(COUNT_PAYEE, without, back);
        for (int p = 0; p < 20; p++) {
            step(engine, payment("a" + p, "U1", "P" + p, 100));
        }
        engine.publish(without);
        step(engine, payment("b", "U1", "P1", 100)); // reaches only U1's shard
        engine.publish(back);
        for (int p = 0; p < 20; p++) {
            step(engine, payment("c" + p, "U1", "P" + p, 100));
        }
        List<JournaledDecision> journal = journaled(engine);
        List<Long> live = liveCounts(journal.subList(21, 41));
        assertThat(live).as("both kinds of shard occur").contains(0L, 1L);
        replayWithout(journal, -1);
        assertThat(rebuilt.stream()
                        .filter(r -> r.sequence() >= journal.get(21).sequence())
                        .sorted(java.util.Comparator.comparingLong(Rebuilt::sequence))
                        .map(Rebuilt::count))
                .isEqualTo(live);
    }

    @Test
    void factsReplayNoticesAChangedRecord() {
        JournaledDecision d = payments(3, Duration.ZERO).getLast();
        var rules = history.exactly(1);
        assertThat(FactsReplay.mismatch(d, rules)).isNull();
        JournaledDecision tampered = new JournaledDecision(
                d.sequence(),
                d.receiveMicros(),
                d.request(),
                d.fingerprint(),
                d.ruleSetVersion(),
                d.profileVersion(),
                io.github.airajena.prahari.core.decision.DecisionAction.ALLOW,
                d.fallback(),
                d.ruleError(),
                d.latencyMicros(),
                d.gatherMicros(),
                d.shardTouches(),
                d.facts(),
                List.of(),
                d.shadowMatches());
        assertThat(FactsReplay.mismatch(tampered, rules)).contains("live said").contains("REVIEW");
    }

    @Test
    void anUnknownBootDoesNotStopTheReplay() {
        List<JournaledDecision> journal = payments(3, Duration.ofSeconds(1));
        CounterReplay replay = replay();
        replay.segment("damaged", JournalReader.UNKNOWN_BOOT, 0);
        journal.forEach(replay::decision);
        replay.finish();
        assertThat(rebuilt).extracting(Rebuilt::count).containsExactly(0L, 1L, 2L);
    }

    @Test
    void twoRuleSetsWithOneVersionAreRefused() {
        assertThatThrownBy(() -> RuleSetHistory.of(COUNT_PAYEE, COUNT_PAYEE)).hasMessageContaining("version 1");
    }
}
