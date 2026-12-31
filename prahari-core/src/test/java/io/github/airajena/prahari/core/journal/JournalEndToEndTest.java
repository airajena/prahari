package io.github.airajena.prahari.core.journal;

import static io.github.airajena.prahari.core.decision.Engines.PATIENT;
import static io.github.airajena.prahari.core.decision.Engines.live;
import static io.github.airajena.prahari.core.decision.Engines.payment;
import static io.github.airajena.prahari.core.decision.Engines.rule;
import static io.github.airajena.prahari.core.decision.Engines.rules;
import static io.github.airajena.prahari.core.journal.Journals.read;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.Engines;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.rule.RuleSet;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Real engine, real writer thread, real files. */
@Timeout(60)
class JournalEndToEndTest {

    private static final RuleSet RULES = rules(
            12,
            PATIENT,
            live("BUSY_USER", "count(user, 1h) >= 1", RuleAction.CHALLENGE),
            live("BIG", "txn.amount > 1000", RuleAction.BLOCK),
            live("MULE", "saturated(payee, 1h) && profile.payee.account_age_days < 7", RuleAction.REVIEW),
            rule("DIVIDES", Checkpoint.PAYMENT, "10 / count(user, 1h) > 1", RuleAction.BLOCK, RuleMode.SHADOW));

    @TempDir
    Path dir;

    private final Engines.ManualClock clock = new Engines.ManualClock();

    private JournalWriter writer(DecisionEngine engine) throws IOException {
        return new JournalWriter(
                engine.journal(), JournalConfig.in(dir), engine.shards().size(), 1, JournalListener.NONE);
    }

    /** FR-38: a decoded record explains the decision without anything else. */
    @Test
    void aRecordHoldsEverythingTheDecisionUsed() throws IOException {
        DecisionEngine engine = Engines.engine(RULES, clock);
        engine.start();
        JournalWriter writer = writer(engine);
        writer.start(engine.nowMicros());
        DecisionRequest request = new DecisionRequest(
                "r2", Checkpoint.PAYMENT, "U1", "D1", "P1", 150_000, "5411", true, true, 99, Map.of("app", "4.2"));
        Decision first = engine.decide(payment("r1", "U1", "P1", 100));
        Decision second = engine.decide(request);
        engine.close();
        writer.close();

        List<JournaledDecision> got = read(dir).decisions;
        assertThat(got)
                .extracting(JournaledDecision::sequence)
                .containsExactly(first.decisionId(), second.decisionId());
        assertThat(got.getFirst().ruleError()).as("divided by a count of 0").isTrue();

        JournaledDecision d = got.getLast();
        assertThat(d.request()).isEqualTo(request);
        assertThat(d.fingerprint()).isEqualTo(request.fingerprint());
        assertThat(d.receiveMicros()).isEqualTo(clock.nowMicros());
        assertThat(d.action()).isEqualTo(second.action());
        assertThat(d.fallback()).isEqualTo(Fallback.NONE);
        assertThat(d.ruleSetVersion()).isEqualTo(12);
        assertThat(d.reasons()).extracting(RULES.ruleIds()::get).isEqualTo(second.reasons());
        assertThat(d.shadowMatches()).extracting(RULES.ruleIds()::get).containsExactly("DIVIDES");
        assertThat(d.latencyMicros()).isPositive();
        assertThat(d.shardTouches())
                .isNotEmpty()
                .allSatisfy(t -> assertThat(t.shardSeq()).isPositive());

        Map<String, JournaledFact> facts = new HashMap<>();
        d.facts().forEach(f -> facts.put(RULES.features().names().get(f.featureId()), f));
        assertThat(facts)
                .containsOnlyKeys(
                        "count(user, 1h, PAYMENT)", "distinct(payee, 1h, PAYMENT)", "profile.payee.account_age_days");
        assertThat(facts.get("count(user, 1h, PAYMENT)").value()).isEqualTo(1);
        assertThat(facts.get("distinct(payee, 1h, PAYMENT)"))
                .as("the value is kept although the rule only asks whether it is saturated")
                .satisfies(f -> {
                    assertThat(f.value()).isEqualTo(1);
                    assertThat(f.saturated()).isFalse();
                });
        assertThat(facts.get("profile.payee.account_age_days").defaulted()).isTrue();

        assertThat(JournalPrinter.print(d, RULES))
                .contains("d-" + second.decisionId(), "BLOCK", "BIG, BUSY_USER", "count(user, 1h, PAYMENT) = 1")
                .contains("₹1500.00", "account_age_days = 0 (default)");
    }

    @Test
    void everyDecisionUnderLoadIsJournaledExactlyOnce() throws Exception {
        DecisionEngine engine = Engines.engine(RULES, clock, 4_096, 65_536, FaultHooks.NONE);
        engine.start();
        JournalWriter writer = writer(engine);
        writer.start(engine.nowMicros());
        Map<Long, Decision> answers = new HashMap<>();
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Decision>> all = new java.util.ArrayList<>();
            for (int i = 0; i < 20_000; i++) {
                String id = "r" + i;
                String user = "U" + i % 300;
                all.add(callers.submit(() -> engine.decide(payment(id, user, "P1", 100))));
            }
            for (Future<Decision> f : all) {
                answers.put(f.get().decisionId(), f.get());
            }
        }
        engine.close();
        writer.close();

        Journals.Contents got = read(dir);
        assertThat(got.damage).isEmpty();
        assertThat(got.decisions).hasSize(20_000);
        for (JournaledDecision d : got.decisions) {
            assertThat(answers.remove(d.sequence()).action()).isEqualTo(d.action());
        }
        assertThat(answers).isEmpty();
    }

    /** FM-JRN-3: a stuck journal turns requests away; the ones it accepted are all written later. */
    @Test
    void aStalledJournalCausesOverloadFallbacksButNeverALostRecord() throws IOException {
        CountDownLatch release = new CountDownLatch(1);
        FaultHooks stall = new FaultHooks() {
            @Override
            public void beforeJournalTake() {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        DecisionEngine engine = Engines.engine(RULES, clock, 64, 8, stall);
        engine.start();
        JournalWriter writer = writer(engine);
        writer.start(engine.nowMicros());
        for (int i = 0; i < 20; i++) {
            Fallback fallback = engine.decide(payment("r" + i, "U1", "P1", 100)).fallback();
            assertThat(fallback).isEqualTo(i < 8 ? Fallback.NONE : Fallback.FALLBACK_OVERLOAD);
        }
        assertThat(engine.stats().unrecorded()).isEqualTo(12);
        release.countDown();
        engine.close();
        writer.close();
        assertThat(read(dir).decisions)
                .extracting(d -> d.request().requestId())
                .containsExactly("r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7");
    }

    @Test
    void inspectFindsDecisionsByRequestAndById() throws IOException {
        Journals.segment(dir, new SegmentName(Journals.HOUR, 0), 1, Journals.decisions(0, 50));
        assertThat(inspect("request", "req-7")).contains("d-7 ", "reasons     rule #4", "1 shown, 50 decisions");
        assertThat(inspect("decision", "d-8")).contains("req-8 ").doesNotContain("req-7 ");
        assertThat(inspect("last", "2")).contains("req-48 ", "req-49 ").doesNotContain("req-47 ");
        assertThat(inspect("request", "nope")).contains("0 shown");
        assertThat(inspect("decision", "x")).contains("not a number");
    }

    private String inspect(String what, String value) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        JournalInspect.run(
                new String[] {dir.toString(), what, value}, new PrintStream(out, true, StandardCharsets.UTF_8));
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void onlyOneProcessMayUseADataDirectory() throws IOException {
        try (DataDir data = DataDir.open(dir)) {
            assertThat(data.journal()).isEqualTo(dir.resolve("journal"));
            assertThatThrownBy(() -> DataDir.open(dir))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("in use by another Prahari process");
        }
        DataDir.open(dir).close();
    }
}
