package io.github.airajena.prahari.core.backtest;

import static io.github.airajena.prahari.core.decision.Engines.PATIENT;
import static io.github.airajena.prahari.core.decision.Engines.live;
import static io.github.airajena.prahari.core.decision.Engines.payment;
import static io.github.airajena.prahari.core.decision.Engines.rule;
import static io.github.airajena.prahari.core.decision.Engines.rules;
import static io.github.airajena.prahari.core.decision.Engines.step;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.backtest.BacktestResult.Mode;
import io.github.airajena.prahari.core.backtest.BacktestResult.Outcome;
import io.github.airajena.prahari.core.backtest.BacktestResult.ScenarioCount;
import io.github.airajena.prahari.core.backtest.BacktestResult.Warning;
import io.github.airajena.prahari.core.counter.CounterTable;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.Engines;
import io.github.airajena.prahari.core.decision.PaymentOutcome;
import io.github.airajena.prahari.core.decision.PendingDecision;
import io.github.airajena.prahari.core.decision.Sequencer;
import io.github.airajena.prahari.core.journal.JournalConfig;
import io.github.airajena.prahari.core.journal.JournalListener;
import io.github.airajena.prahari.core.journal.JournalWriter;
import io.github.airajena.prahari.core.profile.Blocklist;
import io.github.airajena.prahari.core.profile.PayeeProfile;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.profile.UserProfile;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.core.rule.Rollout;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.rule.RuleSet;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.LongFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Small, direct cases for {@link Backtest}. The big random ones are in {@code BacktestVersusLiveTest}. */
class BacktestTest {

    private static final long MB = 1 << 20;

    private static final RuleSet LIVE = rules(
            1,
            PATIENT,
            live("BUSY_PAYEE", "count(payee, 1h) >= 2", RuleAction.REVIEW),
            live("BIG", "txn.amount > 1000", RuleAction.BLOCK));
    private static final ProfileSet PROFILES = new ProfileSet(
            1, Map.of("U1", new UserProfile(10, 5, 100, 200)), Map.of("P1", new PayeeProfile(400, 9, true)));

    @TempDir
    Path dir;

    private final Engines.ManualClock clock = new Engines.ManualClock();
    private final Instant start = Instant.EPOCH.plus(clock.nowMicros(), ChronoUnit.MICROS);
    private DecisionEngine engine;
    private JournalWriter journal;

    private boolean onlyRecordedFacts;
    private LongFunction<ProfileSet> profiles = version -> version == 1 ? PROFILES : null;
    private List<RuleSet> published = List.of(LIVE);
    private final Blocklist blocklist = new Blocklist();
    private Labels labels;
    private long maxBytes = 100 * MB;

    @BeforeEach
    void start() throws IOException {
        engine = new DecisionEngine(
                new EngineConfig(4, QueueType.DEFAULT, 64, 1_024),
                LIVE,
                PROFILES,
                new Sequencer(clock, 0),
                FaultHooks.NONE);
        journal =
                new JournalWriter(engine.journal(), JournalConfig.in(dir), 4, clock.nowMicros(), JournalListener.NONE);
        journal.start(clock.nowMicros());
    }

    @AfterEach
    void stop() throws IOException {
        journal.close();
    }

    private void pay(String id, String user, String payee, long rupees) {
        step(engine, payment(id, user, payee, rupees * 100));
        clock.advance(Duration.ofSeconds(1));
    }

    private Instant now() {
        return Instant.EPOCH.plus(clock.nowMicros(), ChronoUnit.MICROS);
    }

    private BacktestResult test(Instant from, Instant to, RuleDefinition... rules) throws Exception {
        journal.close(); // so that every record is on disk
        return Backtest.run(
                new Backtest.Request(
                        dir,
                        from,
                        to,
                        Backtest.candidates(List.of(rules)),
                        onlyRecordedFacts,
                        new RuleSetHistory(published),
                        profiles,
                        blocklist,
                        labels,
                        maxBytes),
                (read, percent) -> assertThat(percent).isBetween(0, 100));
    }

    private static RuleDefinition candidate(String condition) {
        return live("CANDIDATE", condition, RuleAction.REVIEW);
    }

    private static List<String> codes(BacktestResult result) {
        return result.warnings().stream().map(Warning::code).toList();
    }

    @Test
    void aStricterVersionOfALiveRuleUsesTheRecordedCounters() throws Exception {
        for (int i = 0; i < 5; i++) {
            pay("r" + i, "U" + i, "P1", 10);
        }
        BacktestResult result =
                test(start, now(), candidate("count(payee, 1h) >= 2"), candidate("count(payee, 1h) >= 4"));
        assertThat(result.mode()).isEqualTo(Mode.FACTS);
        assertThat(result.requests()).isEqualTo(5);
        assertThat(result.rules()).extracting(Outcome::matched).containsExactly(3L, 1L);
        assertThat(result.rules().get(0).sampleRequestIds()).containsExactly("r2", "r3", "r4");
        assertThat(result.rules().get(0).matchedAmountPaise()).isEqualTo(3_000);
        assertThat(result.rules().get(0).counters()).allMatch(BacktestResult.CounterSource::live);
        assertThat(result.together().matched()).as("each request once").isEqualTo(3);
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void aCandidateKeepsItsSegmentButIsTestedForEveryone() throws Exception {
        for (int i = 0; i < 5; i++) {
            pay("r" + i, "U" + i, "P1", 10 * (i + 1));
        }
        BacktestResult result = test(
                start,
                now(),
                candidate("txn.amount > 15").with(new Rollout(0, null)),
                candidate("txn.amount > 15").with(new Rollout(0, "txn.amount < 45")));
        assertThat(result.rules()).extracting(Outcome::matched).containsExactly(4L, 3L);
    }

    @Test
    void aCounterThatWasNeverKeptIsRebuiltAndWarmedUpFromBeforeTheRange() throws Exception {
        for (int i = 0; i < 4; i++) {
            pay("r" + i, "U1", "P" + i, 10);
        }
        Instant from = now();
        pay("in-range", "U1", "P9", 10);
        BacktestResult result = test(from, now(), candidate("count(user, 1h) >= 4"), candidate("txn.amount > 5"));
        assertThat(result.mode()).isEqualTo(Mode.RECOMPUTE);
        assertThat(result.requests()).isEqualTo(1);
        assertThat(result.rules().get(0).sampleRequestIds()).containsExactly("in-range");
        assertThat(result.rules().get(0).counters())
                .singleElement()
                .matches(c -> !c.live() && c.counter().toString().equals("count(user, 1h, PAYMENT)"));
        assertThat(codes(result)).as("there is no hour before the first one").containsExactly("COUNTERS_NOT_WARM");
    }

    private void tell(EventType type, String user, String payee, Duration ago, long offset) {
        long happened = clock.nowMicros() - ago.toNanos() / 1_000;
        assertThat(engine.outcomes()
                        .begin(new PaymentOutcome(type, "r", user, "D-" + user, payee, 500, happened, 0, offset)))
                .isTrue();
        while (!engine.outcomes().step()) {
            Engines.runShards(engine);
        }
    }

    /** No live rule reads them, so the shards never kept them, but the journal has every outcome. */
    @Test
    void countersOfOutcomesAreRebuiltFromWhatTheFeedTold() throws Exception {
        clock.advance(Duration.ofHours(1));
        tell(EventType.FAILED, "U1", "P1", Duration.ZERO, 0);
        Instant from = now();
        pay("one", "U1", "P1", 10);
        tell(EventType.FAILED, "U1", "P2", Duration.ofMinutes(30), 1);
        tell(EventType.SUCCESS, "U1", "P1", Duration.ZERO, 2);
        pay("two", "U1", "P1", 10);
        tell(EventType.FAILED, "U1", "P2", Duration.ofMinutes(90), 3); // too old for an hour
        tell(EventType.FAILED, "U1", "P2", Duration.ofHours(30), 4); // too old for anything
        pay("three", "U1", "P1", 10);
        BacktestResult result = test(
                from,
                now(),
                candidate("failed_count(user, 1h) == 1"),
                candidate("failed_count(user, 1h) == 2"),
                candidate("failed_count(user, 24h) == 3"),
                candidate("success_sum(payee, 24h) == 5"),
                candidate("count(user, 1h) == 1"));
        assertThat(result.mode()).isEqualTo(Mode.RECOMPUTE);
        assertThat(result.rules())
                .extracting(Outcome::sampleRequestIds)
                .containsExactly(
                        List.of("one"),
                        List.of("two", "three"),
                        List.of("three"),
                        List.of("two", "three"),
                        List.of("two"));
    }

    @Test
    void theBlocklistIsAsItWasThen() throws Exception {
        pay("before", "U1", "P1", 10);
        clock.advance(Duration.ofMinutes(1));
        long added = clock.nowMicros();
        pay("on", "U1", "P1", 10);
        clock.advance(Duration.ofMinutes(1));
        blocklist.put(new Blocklist.Entry(EntityType.PAYEE, "P1", added, clock.nowMicros()));
        pay("after", "U1", "P1", 10);
        BacktestResult result =
                test(start, now(), candidate("payee.blocklisted"), candidate("device.blocklisted || txn.amount > 99"));
        assertThat(result.mode()).isEqualTo(Mode.FACTS);
        assertThat(result.rules()).extracting(Outcome::sampleRequestIds).containsExactly(List.of("on"), List.of());
    }

    /** What the live rule saw counts, whatever the list says now. */
    @Test
    void aRecordedBlocklistFactIsUsedAsItIs() throws Exception {
        RuleSet withList = rules(2, PATIENT, live("LISTED", "payee.blocklisted", RuleAction.BLOCK));
        engine.publish(withList);
        published = List.of(LIVE, withList);
        engine.blocklist().put(new Blocklist.Entry(EntityType.PAYEE, "P1", 0, Blocklist.Entry.STILL_ON));
        pay("on", "U1", "P1", 10);
        pay("other", "U1", "P2", 10);
        BacktestResult result = test(start, now(), candidate("payee.blocklisted"));
        assertThat(result.rules().getFirst().sampleRequestIds()).containsExactly("on");
    }

    @Test
    void withAnHourOfJournalBeforeTheRangeAnHourCounterIsWarm() throws Exception {
        pay("old", "U1", "P1", 10);
        clock.advance(Duration.ofMinutes(90));
        Instant from = now();
        pay("new", "U1", "P2", 10);
        assertThat(codes(test(from, now(), candidate("count(user, 1h) >= 1")))).isEmpty();
        assertThat(codes(test(from, now(), candidate("count(user, 24h) >= 1")))).containsExactly("COUNTERS_NOT_WARM");
    }

    /** The journal is one file per hour, so this needs the file before the one the range starts in. */
    @Test
    void warmUpReadsTheHourBeforeTheRange() throws Exception {
        Instant nextHour = now().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofHours(1));
        clock.advance(Duration.between(now(), nextHour).minusMinutes(10));
        pay("previous hour", "U1", "P1", 10);
        clock.advance(Duration.ofMinutes(20));
        Instant from = now();
        pay("in-range", "U1", "P2", 10);
        BacktestResult result = test(from, now(), candidate("count(user, 1h) == 1"));
        assertThat(result.rules().getFirst().sampleRequestIds()).containsExactly("in-range");
    }

    @Test
    void aRebuiltCounterKnowsWhenItIsSaturated() throws Exception {
        for (int i = 0; i < CounterTable.DEFAULT_DISTINCT_CAP; i++) {
            PendingDecision paid = engine.begin(payment("r" + i, "U" + i, "P1", 1_000));
            while (!paid.reserve()) {
                Thread.sleep(1); // the journal thread is behind
            }
            assertThat(paid.scatter()).isTrue();
            Engines.runShards(engine);
            paid.gather(Long.MAX_VALUE / 2 + System.nanoTime() / 2);
            paid.decide();
            paid.record();
        }
        clock.advance(Duration.ofSeconds(1));
        pay("one more", "U-last", "P1", 10);
        pay("then", "U-last", "P1", 10);
        BacktestResult result = test(start, now(), candidate("saturated(payee, 1h)"));
        assertThat(result.requests()).isEqualTo(CounterTable.DEFAULT_DISTINCT_CAP + 2);
        assertThat(result.rules().getFirst().sampleRequestIds())
                .contains("then")
                .hasSizeLessThanOrEqualTo(2);
    }

    /** Before the publish nobody recorded the counter, so the whole range uses rebuilt values, not half of it. */
    @Test
    void aCounterRecordedInOnlyPartOfTheRangeIsRebuiltForAllOfIt() throws Exception {
        pay("r0", "U1", "P1", 10);
        pay("r1", "U1", "P1", 10);
        RuleSet second = rules(2, PATIENT, live("BUSY_USER", "count(user, 1h) >= 1", RuleAction.REVIEW));
        engine.publish(second);
        published = List.of(LIVE, second);
        pay("r2", "U1", "P1", 10); // live, this counter was cold and said 0
        BacktestResult result = test(start, now(), candidate("count(user, 1h) >= 2"));
        assertThat(result.mode()).isEqualTo(Mode.RECOMPUTE);
        assertThat(result.rules().getFirst().sampleRequestIds()).containsExactly("r2");
    }

    @Test
    void theRangeIncludesItsStartAndNotItsEnd() throws Exception {
        pay("before", "U1", "P1", 10);
        Instant from = now();
        pay("first", "U1", "P1", 10);
        pay("last", "U1", "P1", 10);
        Instant to = now();
        pay("after", "U1", "P1", 10);
        BacktestResult result = test(from, to, candidate("txn.amount > 1"));
        assertThat(result.rules().getFirst().sampleRequestIds()).containsExactly("first", "last");
    }

    @Test
    void ifOnlyRecordedFactsMayBeUsedAMissingCounterIsAnError() throws Exception {
        pay("r0", "U1", "P1", 10);
        onlyRecordedFacts = true;
        assertThat(test(start, now(), candidate("count(payee, 1h) >= 0")).mode())
                .isEqualTo(Mode.FACTS);
        assertThatThrownBy(() -> test(start, now(), candidate("count(device, 1h) >= 0")))
                .isInstanceOf(BacktestException.class)
                .hasMessageContaining("count(device, 1h, PAYMENT)");
    }

    @Test
    void profileFieldsNobodyRecordedComeFromTheVersionOfThatTime() throws Exception {
        pay("known", "U1", "P1", 10);
        pay("unknown", "U2", "P2", 10);
        RuleDefinition merchant = candidate("profile.payee.is_merchant && profile.user.max_amount_30d == 2");
        assertThat(test(start, now(), merchant).rules().getFirst().sampleRequestIds())
                .containsExactly("known");

        profiles = version -> null;
        BacktestResult without = test(start, now(), merchant);
        assertThat(without.rules().getFirst().matched()).isZero();
        assertThat(codes(without)).containsExactly("PROFILES_GONE");
    }

    @Test
    void aFallbackIsCountedButInNoOtherNumber() throws Exception {
        pay("normal", "U1", "P1", 10);
        PendingDecision late = engine.begin(payment("late", "U1", "P1", 1_000_000));
        assertThat(late.reserve() && late.scatter()).isTrue();
        late.gather(System.nanoTime() - 1);
        late.decide();
        Engines.runShards(engine);
        late.record();
        BacktestResult result = test(start, now().plusSeconds(1), candidate("txn.amount > 1"));
        assertThat(result.requests()).isEqualTo(2);
        assertThat(result.fallbacks()).isEqualTo(1);
        assertThat(result.rules().getFirst().evaluated()).isEqualTo(1);
        assertThat(result.rules().getFirst().sampleRequestIds()).containsExactly("normal");
        assertThat(result.together().evaluated()).isEqualTo(1);
        assertThat(codes(result)).containsExactly("FALLBACKS_LEFT_OUT");
    }

    @Test
    void aRuleOnlySeesItsOwnCheckpointAndFailuresAreCounted() throws Exception {
        pay("p0", "U1", "P1", 10);
        step(engine, Engines.addPayee("a0", "U1", "P1"));
        BacktestResult result = test(
                start,
                now().plusSeconds(1),
                rule("ADDS", Checkpoint.ADD_PAYEE, "count(user, 1h) == 0", RuleAction.CHALLENGE, RuleMode.DRAFT),
                candidate("txn.amount / count(user, 1h) > 5"));
        assertThat(result.rules()).extracting(Outcome::evaluated).containsExactly(1L, 1L);
        assertThat(result.rules().get(0).sampleRequestIds()).containsExactly("a0");
        assertThat(result.rules().get(1).errors()).isEqualTo(1);
    }

    @Test
    void labelsTurnMatchesIntoFraudCaughtAndHonestPeopleBothered() throws Exception {
        pay("f1", "U1", "P1", 900);
        pay("f2", "U1", "P1", 5);
        pay("f3", "U2", "P1", 5);
        pay("h1", "U3", "P1", 900);
        pay("h2", "U4", "P1", 5);
        pay("nobody", "U4", "P1", 900);
        labels = labels(
                "f1,FRAUD,MONEY_MULE,m1,1",
                "f2,FRAUD,MONEY_MULE,m1,2",
                "f3,FRAUD,MONEY_MULE,m2,1",
                "h1,HONEST,SMALL_SHOP,,",
                "h2,HONEST,HONEST,,",
                "elsewhere,FRAUD,CARD_TESTING,c1,1");
        BacktestResult result = test(start, now(), candidate("txn.amount > 100"), candidate("txn.amount > 899"));
        assertThat(result.labelled()).isTrue();
        assertThat(result.rules().get(0).matched()).isEqualTo(3);
        assertThat(result.rules().get(0).scenarios())
                .containsExactly(
                        new ScenarioCount("MONEY_MULE", true, 3, 1, 2, 1),
                        new ScenarioCount("SMALL_SHOP", false, 1, 1, 0, 0),
                        new ScenarioCount("HONEST", false, 1, 0, 0, 0));
        assertThat(result.together().scenarios())
                .isEqualTo(result.rules().get(0).scenarios());
        assertThat(result.warnings()).singleElement().satisfies(w -> {
            assertThat(w.code()).isEqualTo("UNLABELLED_REQUESTS");
            assertThat(w.message()).startsWith("16.7%");
        });

        assertThat(DetectionReport.markdown(start, now(), List.of("A", "B"), result))
                .contains(
                        "| `A` | 3 | 1 (33.33%) | MONEY_MULE 1 (33.33%) | 1 (50.00%) | 1 (50.00%)"
                                + " | SMALL_SHOP 1 (100.00%) |",
                        "| **All rules together** | 3 | 1 (33.33%)",
                        "**on simulated traffic**",
                        "- **UNLABELLED_REQUESTS**: 16.7%");
    }

    @Test
    void labelsOfAnotherRunGiveNoFraudNumbers() throws Exception {
        pay("r0", "U1", "P1", 10);
        labels = labels("other,FRAUD,MONEY_MULE,m1,1");
        BacktestResult result = test(start, now(), candidate("txn.amount > 1"));
        assertThat(result.labelled()).isFalse();
        assertThat(result.rules().getFirst().matched()).isEqualTo(1);
        assertThat(result.rules().getFirst().scenarios()).isEmpty();
        assertThat(codes(result)).containsExactly("UNLABELLED_REQUESTS");
        assertThat(DetectionReport.markdown(start, now(), List.of("A"), result))
                .contains("| `A` | 1 | 1 (100.00%) | 10 |")
                .doesNotContain("Fraud caught");
    }

    private Labels labels(String... rows) throws IOException {
        Path file = Files.createTempFile("labels", ".csv");
        try {
            Files.writeString(file, "request_id,label,scenario,actor_id,step\n" + String.join("\n", rows) + "\n");
            return Labels.read(file, MB);
        } finally {
            Files.delete(file);
        }
    }

    @Test
    void aFileThatIsNotALabelFileIsRefusedWithoutRepeatingIt() throws Exception {
        for (String row : List.of(
                "secret",
                "id,FRAUD,MULE,,,",
                ",FRAUD,MULE,,",
                "id,MAYBE,MULE,,",
                "id,FRAUD,mule|x,,",
                "id,HONEST,,,")) {
            assertThatThrownBy(() -> labels("ok,FRAUD,MULE,m1,1", row))
                    .isInstanceOf(BacktestException.class)
                    .hasMessage("Line 3 of the labels file is not a label.");
        }
        assertThatThrownBy(() -> labels("a,FRAUD,MULE,m1,1", "b,HONEST,MULE,,")).isInstanceOf(BacktestException.class);
        Path other = Files.write(dir.resolve("other"), new byte[] {(byte) 0xFF, 0});
        assertThatThrownBy(() -> Labels.read(other, MB)).isInstanceOf(BacktestException.class);
    }

    /** FM-BT-2: a back-test must fail, not the server. */
    @Test
    void itStopsWhenItNeedsTooMuchMemory() throws Exception {
        for (int i = 0; i < 1_100; i++) {
            step(engine, payment("r" + i, "U" + i, "P1", 100));
            if (i % 500 == 0) {
                while (engine.journal().unfinished() > 0) {
                    Thread.sleep(1);
                }
            }
        }
        maxBytes = MB / 2;
        assertThatThrownBy(() -> test(start, now().plusSeconds(1), candidate("count(user, 1h) >= 1")))
                .isInstanceOf(BacktestException.class)
                .hasMessageContaining("memory");
        maxBytes = 100 * MB;
        assertThat(test(start, now().plusSeconds(1), candidate("count(user, 1h) >= 1"))
                        .requests())
                .isEqualTo(1_100);
    }

    @Test
    void itCanBeStoppedAndHoursWithoutAFileAreReported() throws Exception {
        pay("r0", "U1", "P1", 10);
        clock.advance(Duration.ofHours(3));
        pay("r1", "U1", "P1", 10);
        BacktestResult result = test(start, now(), candidate("txn.amount > 1"));
        assertThat(result.requests()).isEqualTo(2);
        assertThat(result.warnings())
                .singleElement()
                .matches(w -> w.code().equals("NO_JOURNAL_FILE"))
                .matches(w -> w.message().contains("for 2 hour(s)"));
        BacktestResult empty = test(start.minus(Duration.ofDays(1)), start, candidate("txn.amount > 1"));
        assertThat(codes(empty)).contains("NO_REQUESTS", "NO_JOURNAL_FILE");

        assertThatThrownBy(() -> Backtest.run(
                        new Backtest.Request(
                                dir,
                                start,
                                now(),
                                Backtest.candidates(List.of(candidate("txn.amount > 1"))),
                                false,
                                new RuleSetHistory(published),
                                profiles,
                                blocklist,
                                null,
                                maxBytes),
                        (read, percent) -> {
                            throw new CancellationException();
                        }))
                .isInstanceOf(CancellationException.class);
    }

    @Test
    void decisionsOfAnUnknownRuleSetAreRebuiltAndReported() throws Exception {
        pay("r0", "U1", "P1", 10);
        pay("r1", "U1", "P1", 10);
        published = List.of(rules(7, PATIENT, live("OTHER", "txn.amount > 1", RuleAction.REVIEW)));
        BacktestResult result = test(start, now(), candidate("count(payee, 1h) >= 1"));
        assertThat(result.mode()).isEqualTo(Mode.RECOMPUTE);
        assertThat(result.rules().getFirst().sampleRequestIds()).containsExactly("r1");
        assertThat(new ArrayList<>(codes(result))).contains("UNKNOWN_RULE_SET");
    }
}
