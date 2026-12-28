package io.github.airajena.prahari.core.replay;

import static io.github.airajena.prahari.core.decision.Engines.PATIENT;
import static io.github.airajena.prahari.core.decision.Engines.live;
import static io.github.airajena.prahari.core.decision.Engines.payment;
import static io.github.airajena.prahari.core.decision.Engines.rules;
import static io.github.airajena.prahari.core.decision.Engines.step;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.Engines;
import io.github.airajena.prahari.core.decision.IdempotencyConflictException;
import io.github.airajena.prahari.core.journal.TestJournal;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleSet;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Restarting from the journal (design doc §13). Crashes at random moments are in {@link SimulationTest}. */
class RecoveryTest {

    private static final RuleSet RULES = rules(
            1,
            PATIENT,
            live("THIRD", "count(user, 1h) == 2", RuleAction.REVIEW),
            live("DAILY", "count(payee, 24h) >= 1000000", RuleAction.REVIEW),
            live("PAYERS", "distinct_payers(payee, 24h) >= 1000000", RuleAction.REVIEW));

    @TempDir
    Path dir;

    private final Engines.ManualClock clock = new Engines.ManualClock();
    private DecisionEngine engine;
    private TestJournal journal;
    private Recovery recovery;

    private void start(RuleSet rules, int shards) throws IOException {
        start(rules, shards, RuleSetHistory.of(RULES));
    }

    private void start(RuleSet rules, int shards, RuleSetHistory history) throws IOException {
        clock.advance(Duration.ofSeconds(1)); // a real clock starts after the newest record, too
        recovery = Recovery.run(dir, history);
        engine = recovery.engine(
                new EngineConfig(shards, QueueType.DEFAULT, 64, 64),
                rules,
                ProfileSet.EMPTY,
                FaultHooks.NONE,
                newest -> clock);
        journal = new TestJournal(engine.journal(), dir, shards, clock.nowMicros(), System::nanoTime);
    }

    private Decision send(String id, String user, String payee) {
        Decision d = step(engine, payment(id, user, payee, 100));
        journal.step();
        return d;
    }

    private void stop() throws IOException {
        engine.close();
        journal.close();
    }

    @Test
    void anEmptyJournalGivesAFreshEngine() throws IOException {
        start(RULES, 4);
        assertThat(recovery.report().decisions()).isZero();
        assertThat(send("r1", "U1", "P1").reasons()).isEmpty();
        stop();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 4, 8})
    void countersContinueAfterARestartWithAnyNumberOfShards(int shardsAfter) throws IOException {
        start(RULES, 4);
        for (int u = 0; u < 30; u++) {
            send("a" + u, "U" + u, "P1");
            send("b" + u, "U" + u, "P" + u);
        }
        Decision last = send("last", "X", "P1");
        stop();

        start(RULES, shardsAfter);
        for (int u = 0; u < 30; u++) {
            Decision third = send("c" + u, "U" + u, "P1");
            assertThat(third.reasons()).as("two payments before the restart").containsExactly("THIRD");
            assertThat(third.decisionId()).isGreaterThan(last.decisionId());
        }
        stop();
        ReplayCheck.Report check = ReplayCheck.run(dir, RuleSetHistory.of(RULES));
        assertThat(check.isComplete()).as(check.toString()).isTrue();
        assertThat(check.decisions()).isEqualTo(91);
    }

    /** More than one request per microsecond pushes the IDs ahead of the clock they started from. */
    @Test
    void decisionIdsNeverRepeatEvenIfTheyRanAheadOfTheClock() throws IOException {
        start(RULES, 4);
        Decision last = null;
        for (int i = 0; i < 50; i++) {
            last = send("a" + i, "U1", "P1");
        }
        stop();
        DecisionEngine next = Recovery.run(dir, RuleSetHistory.of(RULES))
                .engine(
                        new EngineConfig(4, QueueType.DEFAULT, 64, 64),
                        RULES,
                        ProfileSet.EMPTY,
                        FaultHooks.NONE,
                        newest -> () -> newest + 1);
        assertThat(step(next, payment("b", "U1", "P1", 100)).decisionId()).isEqualTo(last.decisionId() + 1);
    }

    /** FR-13. */
    @Test
    void repeatsAreRecognisedForTheRestOfTheirTenMinutes() throws IOException {
        start(RULES, 4);
        Decision early = send("early", "U1", "P1");
        clock.advance(Duration.ofMinutes(6));
        Decision late = send("late", "U1", "P1");
        send("third", "U1", "P1");
        stop();

        clock.advance(Duration.ofMinutes(3));
        start(RULES, 4);
        assertThat(recovery.report().answersRemembered()).isEqualTo(3);
        assertThat(engine.admit(payment("early", "U1", "P1", 100)).answer().join())
                .isEqualTo(early);
        assertThat(engine.admit(payment("third", "U1", "P1", 100))
                        .answer()
                        .join()
                        .reasons())
                .containsExactly("THIRD");
        assertThatThrownBy(() -> engine.admit(payment("late", "U1", "P1", 999)))
                .isInstanceOf(IdempotencyConflictException.class);

        clock.advance(Duration.ofMinutes(2));
        assertThat(engine.admit(payment("early", "U1", "P1", 100)).isRepeat())
                .as("11 minutes old")
                .isFalse();
        assertThat(engine.admit(payment("late", "U1", "P1", 100)).answer().join())
                .as("5 minutes old")
                .isEqualTo(late);
    }

    @Test
    void onlyTheLastDayIsReadAndThatIsEnough() throws IOException {
        start(RULES, 4);
        for (int hour = 0; hour < 72; hour++) {
            send("h" + hour, "U" + hour % 2, "P1");
            clock.advance(Duration.ofHours(1));
        }
        stop();
        long bytesBefore = Files.list(dir).count();

        start(RULES, 4);
        assertThat(recovery.report().decisions()).isEqualTo(25);
        assertThat(recovery.report().gaps()).isEmpty();
        assertThat(Files.list(dir).count()).as("recovery only reads (FM-REC-1)").isEqualTo(bytesBefore);
        send("after", "U1", "P1");
        stop();
        ReplayCheck.Report check = ReplayCheck.run(dir, RuleSetHistory.of(RULES));
        assertThat(check.isComplete()).as(check.toString()).isTrue();
    }

    /** What a crash leaves behind if it comes between creating a file and writing its first record. */
    @Test
    void reportsProgressPerHourlyFile() throws IOException {
        start(RULES, 4);
        for (int hour = 0; hour < 4; hour++) {
            send("r" + hour, "U1", "P1");
            clock.advance(Duration.ofHours(1));
        }
        stop();
        List<Integer> percent = new ArrayList<>();
        Recovery.run(dir, RuleSetHistory.of(RULES), percent::add);
        assertThat(percent).containsExactly(0, 25, 50, 75, 100);
    }

    @Test
    void aNewestFileWithoutRecordsDoesNotHideTheDayBeforeTheLastRecord() throws IOException {
        start(RULES, 4);
        send("a", "U1", "P1");
        clock.advance(Duration.ofHours(20));
        send("b", "U2", "P1");
        stop();
        Files.createFile(dir.resolve("journal-2026-01-01T00.seg"));
        start(RULES, 4);
        assertThat(recovery.report().decisions()).isEqualTo(2);
        stop();
    }

    /**
     * The rule set active at the restart has no counters for payees, the next one has them again. A shard
     * with no message in between must keep counting, because that is all a replay can see.
     */
    @Test
    void aRestartAloneDoesNotChangeWhichCountersAShardKeeps() throws IOException {
        RuleSet without = rules(2, PATIENT, live("USER", "count(user, 1h) >= 100", RuleAction.REVIEW));
        RuleSet back = rules(3, PATIENT, live("THIRD", "count(payee, 1h) >= 1", RuleAction.REVIEW));
        RuleSet first = rules(1, PATIENT, live("THIRD", "count(payee, 1h) >= 1", RuleAction.REVIEW));
        RuleSetHistory all = RuleSetHistory.of(first, without, back);
        start(first, 4, all);
        for (int p = 0; p < 20; p++) {
            send("a" + p, "U1", "P" + p);
        }
        stop();
        start(without, 4, all);
        engine.publish(back);
        for (int p = 0; p < 20; p++) {
            assertThat(send("b" + p, "U1", "P" + p).reasons()).containsExactly("THIRD");
        }
        stop();
        ReplayCheck.Report check = ReplayCheck.run(dir, all);
        assertThat(check.isComplete()).as(check.toString()).isTrue();
    }

    @Test
    void anEngineMayNotStartWithOlderRulesThanTheJournalUsed() throws IOException {
        RuleSet newer = rules(2, PATIENT, live("ANY", "txn.amount > 1", RuleAction.REVIEW));
        start(RULES, 4);
        engine.publish(newer);
        send("a", "U1", "P1");
        stop();
        // Rules without counters touch no shard, so use some that do.
        RuleSet counting = rules(3, PATIENT, live("ANY", "count(user, 1h) > 1", RuleAction.REVIEW));
        start(counting, 4);
        send("b", "U1", "P1");
        stop();
        Recovery all = Recovery.run(dir, RuleSetHistory.of(RULES, newer, counting));
        assertThatThrownBy(() ->
                        all.engine(EngineConfig.defaults(), RULES, ProfileSet.EMPTY, FaultHooks.NONE, newest -> clock))
                .hasMessageContaining("rule set 3");
    }
}
