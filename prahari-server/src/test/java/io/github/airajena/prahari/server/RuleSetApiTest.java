package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.replay.ReplayCheck;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;

/** Publish and rollback, S1 to S4 (05 §3.6), and their effect on live decisions. */
@ExtendWith(OutputCaptureExtension.class)
class RuleSetApiTest {

    @TempDir
    Path data;

    private final TestDatabase database = new TestDatabase();
    private TestServer server;

    @BeforeEach
    void start() {
        server = TestServer.start(database, data);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    void theFirstStartPublishesAnEmptyRuleSet() {
        JsonNode current = server.get("/api/v1/rule-sets/current").expect(200);
        assertThat(current.get("version").asLong()).isEqualTo(1);
        assertThat(current.get("publishedBy").asString()).isEqualTo("prahari");
        assertThat(current.at("/config/timeLimitMs").asInt()).isEqualTo(20);
        assertThat(current.at("/config/fallbackThresholdPaise").asLong()).isEqualTo(200_000);
        assertThat(server.pay("r1", "U1", "P1", 100_000_000).ruleSetVersion()).isEqualTo(1);
    }

    @Test
    void aPublishDecidesTheNextRequestAndOnlyShadowAndLiveRulesRun() {
        server.rule("LIVE_RULE", "txn.amount > 100", "REVIEW", "LIVE");
        server.rule("SHADOW_RULE", "txn.amount > 100", "BLOCK", "SHADOW");
        server.rule("DRAFT_RULE", "txn.amount > 100", "BLOCK", "DRAFT");
        server.rule("DISABLED_RULE", "txn.amount > 100", "BLOCK", "LIVE");
        server.mode("DISABLED_RULE", "DISABLED").expect(200);
        assertThat(server.pay("before", "U1", "P1", 20_000).action()).isEqualTo(DecisionAction.ALLOW);

        JsonNode published = server.publish();
        assertThat(published.get("version").asLong()).isEqualTo(2);
        assertThat(published.get("publishedBy").asString()).isEqualTo("tester");
        assertThat(published.get("summary").toString()).isEqualTo("{\"live\":1,\"shadow\":1}");
        assertThat(published.get("rules").toString())
                .isEqualTo("[{\"id\":\"LIVE_RULE\",\"version\":1,\"mode\":\"LIVE\",\"rolloutPercent\":100},"
                        + "{\"id\":\"SHADOW_RULE\",\"version\":1,\"mode\":\"SHADOW\",\"rolloutPercent\":100}]");

        Decision after = server.pay("after", "U1", "P1", 20_000);
        assertThat(after.ruleSetVersion()).isEqualTo(2);
        assertThat(after.reasons()).containsExactly("LIVE_RULE");
        assertThat(after.action()).isEqualTo(DecisionAction.REVIEW);
    }

    @Test
    void aSavedChangeDoesNothingUntilItIsPublished() {
        server.rule("AMOUNT", "txn.amount > 100", "REVIEW", "LIVE");
        server.publish();
        server.put("/api/v1/rules/AMOUNT", """
                {"baseVersion": 1, "condition": "txn.amount > 1000", "action": "BLOCK", "description": "Later."}""").expect(200);
        assertThat(server.pay("r1", "U1", "P1", 20_000).reasons()).containsExactly("AMOUNT");
        server.publish();
        assertThat(server.pay("r2", "U1", "P1", 20_000).reasons()).isEmpty();
        assertThat(server.pay("r3", "U1", "P1", 200_000).action()).isEqualTo(DecisionAction.BLOCK);
    }

    @Test
    void oneBrokenRuleStopsTheWholePublish(CapturedOutput output) {
        server.rule("GOOD", "txn.amount > 100", "REVIEW", "LIVE");
        server.publish();
        server.rule("ALSO_GOOD", "device.is_new", "REVIEW", "LIVE");
        server.rule("BROKEN", "txn.amount > 5", "BLOCK", "LIVE");
        // The API refuses to save such a rule. A newer compiler could still find an old one wrong.
        database.run("UPDATE rule_versions SET condition = 'txn.amount > ' WHERE rule_id = 'BROKEN'");

        var answer = server.post("/api/v1/rule-sets", "{}");
        assertThat(server.send("GET", "/actuator/prometheus", null, null).raw().body())
                .contains("prahari_ruleset_publishes_total{result=\"compile_error\"} 1.0");
        assertThat(output.getOut())
                .contains("\"event\":\"ruleset_publish_rejected\"", "\"rules\":[\"BROKEN\"]")
                .doesNotContain("txn.amount");
        answer.expectError(422, "PUBLISH_FAILED");
        assertThat(answer.body().at("/error/details").size()).isEqualTo(1);
        assertThat(answer.body().at("/error/details/0/ruleId").asString()).isEqualTo("BROKEN");
        assertThat(answer.body().at("/error/details/0/column").asInt()).isPositive();

        assertThat(server.get("/api/v1/rule-sets/current")
                        .expect(200)
                        .get("version")
                        .asLong())
                .isEqualTo(2);
        assertThat(database.value("SELECT max(rule_set_version) FROM rule_sets"))
                .isEqualTo("2");
        assertThat(server.pay("r1", "U1", "P1", 20_000).ruleSetVersion()).isEqualTo(2);

        // The broken rule can still be read and switched off, and then the rest goes live.
        assertThat(server.get("/api/v1/rules/BROKEN")
                        .expect(200)
                        .get("featurePlan")
                        .isNull())
                .isTrue();
        server.mode("BROKEN", "DISABLED").expect(200);
        assertThat(server.publish().get("version").asLong()).isEqualTo(3);
    }

    @Test
    void ifSavingFailsHalfwayNothingIsSavedAndNothingIsSwapped() {
        server.rule("GOOD", "txn.amount > 100", "REVIEW", "LIVE");
        server.publish();
        // The row of the rule set is still accepted, then the row of its first rule is not.
        database.run("ALTER TABLE rule_set_rules ADD CONSTRAINT broken CHECK (position < 0) NOT VALID");
        server.post("/api/v1/rule-sets", "{}").expectError(500, "INTERNAL");
        assertThat(database.value("SELECT max(rule_set_version) FROM rule_sets"))
                .isEqualTo("2");
        assertThat(server.pay("r1", "U1", "P1", 20_000).ruleSetVersion()).isEqualTo(2);

        database.run("ALTER TABLE rule_set_rules DROP CONSTRAINT broken");
        assertThat(server.publish().get("version").asLong()).isEqualTo(3);
    }

    @Test
    void tooManyRulesAreRefusedAsAWhole() {
        database.run("INSERT INTO rules (rule_id, created_by)"
                + " SELECT 'MANY_' || n, 'test' FROM generate_series(1, 501) n");
        database.run("INSERT INTO rule_versions"
                + " (rule_id, version_no, checkpoint, action, condition, description, created_by)"
                + " SELECT rule_id, 1, 'PAYMENT', 'REVIEW', 'device.is_new', 'Many.', 'test' FROM rules");
        database.run("INSERT INTO rule_mode_changes (rule_id, to_mode, changed_by)"
                + " SELECT rule_id, 'SHADOW', 'test' FROM rules");
        var answer = server.post("/api/v1/rule-sets", "{}");
        answer.expectError(422, "PUBLISH_FAILED");
        assertThat(answer.body().at("/error/details/0/message").asString()).contains("the limit is 500");
    }

    @Test
    void theConfigurationIsCheckedAndWhatIsLeftOutStays() {
        for (String config : List.of(
                "{\"timeLimitMs\": 0}",
                "{\"timeLimitMs\": 201}",
                "{\"timeLimitMs\": 20.7}",
                "{\"timeLimitMs\": 99999999999}",
                "{\"timeLimitMS\": 50}",
                "{\"fallbackThresholdPaise\": -1}")) {
            server.post("/api/v1/rule-sets", "{\"config\": " + config + "}").expectError(400, "VALIDATION_FAILED");
        }
        assertThat(server.engine().ruleSet().version()).isEqualTo(1);

        server.post("/api/v1/rule-sets", "{\"config\": {\"timeLimitMs\": 50}}").expect(201);
        assertThat(server.engine().ruleSet().config().timeLimit()).isEqualTo(Duration.ofMillis(50));
        server.post("/api/v1/rule-sets", "{\"config\": {\"fallbackThresholdPaise\": 0}}")
                .expect(201);
        assertThat(server.engine().ruleSet().config().timeLimit()).isEqualTo(Duration.ofMillis(50));
        assertThat(server.engine().ruleSet().config().fallbackThresholdPaise()).isZero();
        JsonNode published = server.post("/api/v1/rule-sets", null).expect(201);
        assertThat(published.get("config").toString()).isEqualTo("{\"timeLimitMs\":50,\"fallbackThresholdPaise\":0}");
        assertThat(published.at("/warnings/0/code").asString()).isEqualTo("EMPTY_RULE_SET");
    }

    @Test
    void anExpectedVersionStopsAPublishThatWouldOverwriteAnother() {
        server.post("/api/v1/rule-sets", "{\"expectedCurrentVersion\": 1}").expect(201);
        server.post("/api/v1/rule-sets", "{\"expectedCurrentVersion\": 1}").expectError(409, "RULE_SET_CONFLICT");
        server.post("/api/v1/rule-sets/1/rollback", "{\"expectedCurrentVersion\": 1}")
                .expectError(409, "RULE_SET_CONFLICT");
    }

    @Test
    void newCountersAreReportedAsColdAndKeptOnesAreNot() {
        server.rule("PAYERS", "distinct_payers(payee, 1h) >= 20", "REVIEW", "SHADOW");
        server.rule("PAIR", "pair_count(user, payee, 24h) >= 3", "REVIEW", "SHADOW");
        List<String> messages = new ArrayList<>();
        server.publish().get("warnings").forEach(w -> {
            assertThat(w.get("code").asString()).isEqualTo("COLD_COUNTER");
            messages.add(w.get("message").asString() + " " + w.get("rules"));
        });
        assertThat(messages)
                .containsExactlyInAnyOrder(
                        "distinct_payers(payee, 1h) at PAYMENT was not kept before this publish."
                                + " It starts at 0 and is fully warm after 1 hour. [\"PAYERS\"]",
                        "pair_count(user, payee, 24h) at PAYMENT was not kept before this publish."
                                + " It starts at 0 and is fully warm after 24 hours. [\"PAIR\"]");
        assertThat(server.publish().get("warnings")).isEmpty();
    }

    @Test
    void aRollbackPublishesAnExactCopyOfAnOlderRuleSet() {
        server.rule("LIMIT", "txn.amount > 100", "REVIEW", "LIVE");
        server.publish(); // 2
        server.put("/api/v1/rules/LIMIT", """
                {"baseVersion": 1, "condition": "txn.amount > 1", "action": "BLOCK", "description": "Oops."}""").expect(200);
        server.post("/api/v1/rule-sets", "{\"config\": {\"timeLimitMs\": 100}}").expect(201); // 3
        assertThat(server.pay("r1", "U1", "P1", 500).action()).isEqualTo(DecisionAction.BLOCK);

        JsonNode rolledBack = server.post("/api/v1/rule-sets/2/rollback", "{\"comment\": \"Too strict.\"}")
                .expect(201);
        assertThat(rolledBack.get("version").asLong()).isEqualTo(4);
        assertThat(rolledBack.get("rollbackOf").asLong()).isEqualTo(2);
        assertThat(rolledBack.at("/config/timeLimitMs").asInt()).isEqualTo(200);
        assertThat(rolledBack.at("/rules/0/version").asInt()).isEqualTo(1);
        assertThat(rolledBack.at("/warnings/0/code").asString()).isEqualTo("RULES_DIFFER_FROM_ACTIVE");
        assertThat(server.pay("r2", "U1", "P1", 500).action()).isEqualTo(DecisionAction.ALLOW);
        assertThat(server.pay("r3", "U1", "P1", 20_000).action()).isEqualTo(DecisionAction.REVIEW);
        server.post("/api/v1/rule-sets/99/rollback", "{}").expectError(404, "NOT_FOUND");

        JsonNode page = server.get("/api/v1/rule-sets?limit=3").expect(200);
        assertThat(page.get("items").valueStream().map(s -> s.get("version").asInt() + " " + s.get("active")))
                .containsExactly("4 true", "3 false", "2 false");
        assertThat(server.get("/api/v1/rule-sets?limit=3&cursor="
                                + page.get("nextCursor").asString())
                        .expect(200)
                        .at("/items/0/version")
                        .asInt())
                .isEqualTo(1);
        JsonNode three = server.get("/api/v1/rule-sets/3").expect(200);
        assertThat(three.get("active").asBoolean()).isFalse();
        assertThat(three.at("/rules/0/condition").asString()).isEqualTo("txn.amount > 1");
        server.get("/api/v1/rule-sets/99").expectError(404, "NOT_FOUND");
    }

    /** The way a rule goes live: to 10%, to everyone, and back when it was too much (FR-36, FR-35). */
    @Test
    void aRuleGoesLiveStepByStepAndARollbackBringsBackTheStepBefore() throws Exception {
        server.rule("STEPS", "txn.amount > 1", "BLOCK", "LIVE");
        server.rollout("STEPS", 1, 10, null).expect(200);
        server.publish(); // 2
        Set<Integer> atTen = blocked("a");
        assertThat(atTen).hasSizeBetween(1, 30);
        assertThat(blocked("b")).as("the same payers every time").isEqualTo(atTen);

        server.rollout("STEPS", 2, 50, null).expect(200);
        assertThat(blocked("c")).as("not published yet").isEqualTo(atTen);
        server.publish(); // 3
        assertThat(blocked("d")).hasSizeBetween(30, 70).containsAll(atTen);

        server.rollout("STEPS", 3, 100, "txn.merchant_category == \"games\"").expect(200);
        server.publish(); // 4
        assertThat(blocked("e")).as("no payment here is for games").isEmpty();

        JsonNode back = server.post("/api/v1/rule-sets/2/rollback", "{}").expect(201);
        assertThat(back.at("/rules/0/rolloutPercent").asInt()).isEqualTo(10);
        assertThat(blocked("f")).isEqualTo(atTen);
        JsonNode four = server.get("/api/v1/rule-sets/4").expect(200);
        assertThat(four.at("/rules/0/rolloutPercent").asInt()).isEqualTo(100);
        assertThat(four.at("/rules/0/segment").asString()).isEqualTo("txn.merchant_category == \"games\"");

        // The journal knows nothing about rollouts. The rule sets in Postgres do, and that is enough.
        server.close();
        server = TestServer.start(database, data);
        RuleSetHistory history = server.history();
        server.close();
        ReplayCheck.Report replay = ReplayCheck.run(data.resolve("journal"), history);
        assertThat(replay.decisions()).isEqualTo(600);
        assertThat(replay.matches()).as(replay.toString()).isTrue();
    }

    /** Which of 100 payers are blocked. */
    private Set<Integer> blocked(String round) {
        Set<Integer> blocked = new HashSet<>();
        for (int i = 0; i < 100; i++) {
            if (server.pay(round + i, "U" + i, "P1", 200).action() == DecisionAction.BLOCK) {
                blocked.add(i);
            }
        }
        return blocked;
    }

    @Test
    void publishesAtTheSameMomentGetTheirOwnVersionsInOrder() throws Exception {
        int publishes = 20;
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Future<Long>> versions = new ArrayList<>();
            for (int i = 0; i < publishes; i++) {
                versions.add(pool.submit(() -> server.post("/api/v1/rule-sets", "{}")
                        .expect(201)
                        .get("version")
                        .asLong()));
            }
            List<Long> got = new ArrayList<>();
            for (Future<Long> version : versions) {
                got.add(version.get());
            }
            assertThat(got).doesNotHaveDuplicates().hasSize(publishes).allMatch(v -> v >= 2 && v <= publishes + 1);
        }
        assertThat(server.engine().ruleSet().version()).isEqualTo(publishes + 1);
        assertThat(database.value("SELECT max(rule_set_version) FROM rule_sets"))
                .isEqualTo(Integer.toString(publishes + 1));
    }

    /** Every published version has its own rule, so a decision that mixes two versions would show (FR-5). */
    @Test
    void publishesUnderLoadNeverMixTwoRuleSets() throws Exception {
        Map<Long, String> ruleOf = new ConcurrentHashMap<>();
        List<Decision> decisions = java.util.Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean done = new AtomicBoolean();
        server.rule("SET_0", "txn.amount > 1", "REVIEW", "LIVE");
        ruleOf.put(server.publish().get("version").asLong(), "SET_0");
        try (ExecutorService pool = Executors.newFixedThreadPool(3)) {
            List<Future<?>> callers = new ArrayList<>();
            for (int t = 0; t < 3; t++) {
                int caller = t;
                callers.add(pool.submit(() -> {
                    for (int i = 0; !done.get(); i++) {
                        decisions.add(server.pay("c" + caller + "-" + i, "U" + i % 50, "P1", 20_000));
                        Thread.sleep(1);
                    }
                    return null;
                }));
            }
            try {
                for (int i = 1; i <= 20; i++) {
                    server.mode("SET_" + (i - 1), "DISABLED").expect(200);
                    server.rule("SET_" + i, "txn.amount > 1 && count(user, 1h) >= 0", "REVIEW", "LIVE");
                    ruleOf.put(server.publish().get("version").asLong(), "SET_" + i);
                }
            } finally {
                done.set(true);
            }
            for (Future<?> caller : callers) {
                caller.get();
            }
        }
        List<Decision> ruled =
                decisions.stream().filter(d -> d.fallback() == Fallback.NONE).toList();
        assertThat(ruled).allSatisfy(d -> assertThat(d.reasons()).containsExactly(ruleOf.get(d.ruleSetVersion())));
        assertThat(ruled.stream().map(Decision::ruleSetVersion).distinct().count())
                .isGreaterThan(10);
    }
}
