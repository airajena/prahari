package io.github.airajena.prahari.server;

import static io.github.airajena.prahari.server.TestServer.ruleJson;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

/** The rule endpoints R1 to R7 (05 §3.5). */
class RuleApiTest {

    @TempDir
    static Path data;

    private static final TestDatabase DATABASE = new TestDatabase();
    private static TestServer server;

    @BeforeAll
    static void start() {
        server = TestServer.start(DATABASE, data);
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    @Test
    void aNewRuleIsADraftWithVersion1AndItsFeaturePlan() {
        var answer =
                server.post("/api/v1/rules", ruleJson("CREATED", "txn.amount <= 10 && count(user, 1m) >= 5", "BLOCK"));
        JsonNode rule = answer.expect(201);
        assertThat(answer.raw().headers().firstValue("Location")).hasValue("/api/v1/rules/CREATED");
        assertThat(rule.get("version").asInt()).isEqualTo(1);
        assertThat(rule.get("mode").asString()).isEqualTo("DRAFT");
        assertThat(rule.get("source").asString()).isEqualTo("HUMAN");
        assertThat(rule.get("createdBy").asString()).isEqualTo("tester");
        assertThat(rule.get("createdAt").asString()).endsWith("Z");
        assertThat(rule.at("/featurePlan/counters").toString())
                .isEqualTo(
                        "[{\"function\":\"count\",\"entity\":\"user\",\"window\":\"1m\",\"checkpoint\":\"PAYMENT\"}]");
        assertThat(rule.at("/featurePlan/requestFields").toString()).isEqualTo("[\"txn.amount\"]");
        assertThat(rule.get("warnings")).isEmpty();

        JsonNode read = server.get("/api/v1/rules/CREATED").expect(200);
        assertThat(read.get("condition").asString()).isEqualTo("txn.amount <= 10 && count(user, 1m) >= 5");
        assertThat(read.has("warnings")).isFalse();
    }

    @Test
    void aRuleThatDoesNotCompileIsNotSaved() {
        var answer = server.post("/api/v1/rules", ruleJson("TYPO", "txn.amout > 1", "BLOCK"));
        answer.expectError(422, "RULE_COMPILE_FAILED");
        JsonNode detail = answer.body().at("/error/details/0");
        assertThat(detail.get("ruleId").asString()).isEqualTo("TYPO");
        assertThat(detail.get("field").asString()).isEqualTo("condition");
        assertThat(detail.get("line").asInt()).isEqualTo(1);
        assertThat(detail.get("column").asInt()).isEqualTo(1);
        assertThat(detail.get("message").asString()).contains("Did you mean 'txn.amount'?");
        server.get("/api/v1/rules/TYPO").expectError(404, "NOT_FOUND");
    }

    @Test
    void badRequestsAreRefusedWithEveryProblem() {
        var answer = server.post("/api/v1/rules", """
                {"id": "BAD", "checkpoint": "LOGIN", "condition": "device.is_new", "action": "ALLOW"}""");
        answer.expectError(400, "VALIDATION_FAILED");
        assertThat(answer.body()
                        .at("/error/details")
                        .valueStream()
                        .map(d -> d.get("field").asString()))
                .containsExactly("checkpoint", "action");

        server.post("/api/v1/rules", ruleJson("lower case", "device.is_new", "BLOCK"))
                .expectError(400, "VALIDATION_FAILED");
        server.post("/api/v1/rules", ruleJson("FALLBACK_X", "device.is_new", "BLOCK"))
                .expectError(400, "VALIDATION_FAILED");
        server.post("/api/v1/rules", ruleJson("NUL_IN_TEXT", "device.is_new\0", "BLOCK"))
                .expectError(400, "VALIDATION_FAILED");
        server.post("/api/v1/rules", "{\"id\": ").expectError(400, "VALIDATION_FAILED");
        server.post("/api/v1/rules", null).expectError(400, "VALIDATION_FAILED");
        server.post("/api/v1/rules", "{\"id\": \"MISSPELT\", \"acton\": \"BLOCK\"}")
                .expectError(400, "VALIDATION_FAILED");
        server.send("DELETE", "/api/v1/rules/X", null, TestServer.KEY).expectError(405, "METHOD_NOT_ALLOWED");
        server.get("/api/v1/nothing-here").expectError(404, "NOT_FOUND");
    }

    @Test
    void anIdCanBeUsedOnlyOnceEvenAtTheSameMoment() throws Exception {
        List<Integer> statuses = together(
                8,
                () -> server.post("/api/v1/rules", ruleJson("RACE", "device.is_new", "BLOCK"))
                        .status());
        assertThat(statuses).containsOnlyOnce(201).containsOnly(201, 409);
        server.post("/api/v1/rules", ruleJson("RACE", "device.is_new", "BLOCK")).expectError(409, "ALREADY_EXISTS");
    }

    @Test
    void anEditAddsAVersionAndKeepsTheOldOne() {
        server.rule("EDITED", "txn.amount > 100", "REVIEW", "SHADOW");
        JsonNode edited = server.put("/api/v1/rules/EDITED", """
                {"baseVersion": 1, "condition": "txn.amount > 200", "action": "BLOCK", "description": "Stricter."}""").expect(200);
        assertThat(edited.get("version").asInt()).isEqualTo(2);
        assertThat(edited.get("mode").asString()).isEqualTo("SHADOW");
        assertThat(edited.at("/warnings/0/code").asString()).isEqualTo("UNPUBLISHED_CHANGE");

        JsonNode old = server.get("/api/v1/rules/EDITED?version=1").expect(200);
        assertThat(old.get("condition").asString()).isEqualTo("txn.amount > 100");
        assertThat(old.get("action").asString()).isEqualTo("REVIEW");
        server.get("/api/v1/rules/EDITED?version=3").expectError(404, "NOT_FOUND");
        server.get("/api/v1/rules/EDITED?version=x").expectError(400, "VALIDATION_FAILED");

        server.put("/api/v1/rules/EDITED", """
                {"baseVersion": 1, "condition": "txn.amount > 9", "action": "BLOCK", "description": "Too late."}""").expectError(409, "VERSION_CONFLICT");
        server.put("/api/v1/rules/EDITED", """
                {"baseVersion": 2, "condition": "txn.amount >", "action": "BLOCK", "description": "Broken."}""").expectError(422, "RULE_COMPILE_FAILED");
        assertThat(server.get("/api/v1/rules/EDITED").expect(200).get("version").asInt())
                .isEqualTo(2);
    }

    @Test
    void aRolloutIsANewVersionWithTheSameCondition() {
        server.rule("ROLLED", "txn.amount > 100", "REVIEW", "LIVE");
        JsonNode first = server.get("/api/v1/rules/ROLLED").expect(200);
        assertThat(first.get("rolloutPercent").asInt()).isEqualTo(100);
        assertThat(first.get("segment").isNull()).isTrue();

        JsonNode tenth = server.rollout("ROLLED", 1, 10, "payee.is_new && !device.is_new")
                .expect(200);
        assertThat(tenth.get("version").asInt()).isEqualTo(2);
        assertThat(tenth.get("rolloutPercent").asInt()).isEqualTo(10);
        assertThat(tenth.get("segment").asString()).isEqualTo("payee.is_new && !device.is_new");
        assertThat(tenth.get("condition").asString()).isEqualTo("txn.amount > 100");
        assertThat(tenth.at("/warnings/0/code").asString()).isEqualTo("UNPUBLISHED_CHANGE");
        assertThat(tenth.at("/featurePlan/requestFields").toString())
                .isEqualTo("[\"txn.amount\",\"device.is_new\",\"payee.is_new\"]");

        JsonNode edited = server.put("/api/v1/rules/ROLLED", """
                {"baseVersion": 2, "condition": "txn.amount > 200", "action": "BLOCK", "description": "Stricter."}""").expect(200);
        assertThat(edited.get("rolloutPercent").asInt())
                .as("an edit is not a rollout")
                .isEqualTo(10);
        assertThat(edited.get("segment").asString()).isEqualTo("payee.is_new && !device.is_new");

        JsonNode everywhere = server.rollout("ROLLED", 3, 0, null).expect(200);
        assertThat(everywhere.get("rolloutPercent").asInt()).isZero();
        assertThat(everywhere.get("segment").isNull()).isTrue();
        assertThat(everywhere.get("condition").asString()).isEqualTo("txn.amount > 200");

        JsonNode history = server.get("/api/v1/rules/ROLLED/history").expect(200);
        assertThat(history.get("items")
                        .valueStream()
                        .filter(e -> e.has("version"))
                        .map(e -> e.get("rolloutPercent") + " " + e.get("segment")))
                .containsExactly(
                        "0 null",
                        "10 \"payee.is_new && !device.is_new\"",
                        "10 \"payee.is_new && !device.is_new\"",
                        "100 null");
        assertThat(server.get("/api/v1/rules?mode=LIVE")
                        .expect(200)
                        .get("items")
                        .valueStream())
                .anyMatch(r -> r.get("id").asString().equals("ROLLED")
                        && r.get("rolloutPercent").asInt() == 0);
    }

    @Test
    void badRolloutsAreRefused() {
        server.rule("BAD_ROLLOUT", "txn.amount > 100", "REVIEW", "SHADOW");
        for (Integer percent : Arrays.asList(null, -1, 101)) {
            var answer = server.rollout("BAD_ROLLOUT", 1, percent, null);
            answer.expectError(400, "VALIDATION_FAILED");
            assertThat(answer.body().at("/error/details/0/field").asString()).isEqualTo("rolloutPercent");
        }
        server.rollout("BAD_ROLLOUT", null, 10, null).expectError(400, "VALIDATION_FAILED");
        server.rollout("BAD_ROLLOUT", 1, 10, "device.is_new\0").expectError(400, "VALIDATION_FAILED");
        server.rollout("BAD_ROLLOUT", 2, 10, null).expectError(409, "VERSION_CONFLICT");
        server.rollout("NO_SUCH_RULE", 1, 10, null).expectError(404, "NOT_FOUND");

        var counter = server.rollout("BAD_ROLLOUT", 1, 10, "device.is_new && count(user, 1h) > 1");
        counter.expectError(422, "RULE_COMPILE_FAILED");
        JsonNode detail = counter.body().at("/error/details/0");
        assertThat(detail.get("field").asString()).isEqualTo("segment");
        assertThat(detail.get("column").asInt()).isEqualTo(18);
        assertThat(server.get("/api/v1/rules/BAD_ROLLOUT")
                        .expect(200)
                        .get("version")
                        .asInt())
                .isEqualTo(1);
    }

    @Test
    void ofManyEditsOfTheSameVersionOneWins() throws Exception {
        server.rule("CONTESTED", "txn.amount > 100", "REVIEW", "DRAFT");
        List<Integer> statuses =
                together(8, () -> server.put("/api/v1/rules/CONTESTED", """
                {"baseVersion": 1, "condition": "txn.amount > 200", "action": "BLOCK", "description": "Mine."}""").status());
        assertThat(statuses).containsOnlyOnce(200).containsOnly(200, 409);
    }

    @ParameterizedTest
    @CsvSource({
        "DRAFT, LIVE, 409",
        "DRAFT, DRAFT, 409",
        "DRAFT, SHADOW, 200",
        "DRAFT, DISABLED, 200",
        "SHADOW, LIVE, 200",
        "SHADOW, DRAFT, 200",
        "SHADOW, DISABLED, 200",
        "LIVE, SHADOW, 200",
        "LIVE, DISABLED, 200",
        "LIVE, DRAFT, 409",
        "DISABLED, LIVE, 409",
        "DISABLED, DRAFT, 200",
        "DISABLED, SHADOW, 200"
    })
    void aRuleMustPassThroughShadowBeforeLive(String from, String to, int status) {
        String id = "MODE_" + from + "_" + to;
        server.rule(id, "device.is_new", "REVIEW", from.equals("DISABLED") ? "DRAFT" : from);
        if (from.equals("DISABLED")) {
            server.mode(id, "DISABLED").expect(200);
        }
        var answer = server.mode(id, to);
        if (status == 409) {
            answer.expectError(409, "INVALID_MODE_TRANSITION");
        } else {
            assertThat(answer.expect(200).get("mode").asString()).isEqualTo(to);
            assertThat(answer.body().get("effectiveAfterPublish").asBoolean()).isTrue();
        }
        assertThat(server.get("/api/v1/rules/" + id).expect(200).get("mode").asString())
                .isEqualTo(status == 200 ? to : from);
    }

    @Test
    void modeChangesNeedAKnownModeAndRule() {
        server.rule("UNKNOWN_MODE", "device.is_new", "REVIEW", "DRAFT");
        server.mode("UNKNOWN_MODE", "PAUSED").expectError(400, "VALIDATION_FAILED");
        server.mode("NO_SUCH_RULE", "SHADOW").expectError(404, "NOT_FOUND");
    }

    @Test
    void historyShowsVersionsAndModeChangesNewestFirstPageByPage() {
        server.rule("STORY", "txn.amount > 1", "REVIEW", "LIVE");
        server.put("/api/v1/rules/STORY", """
                {"baseVersion": 1, "condition": "txn.amount > 2", "action": "BLOCK", "description": "Second."}""").expect(200);

        List<String> events = new ArrayList<>();
        String cursor = "";
        do {
            JsonNode page =
                    server.get("/api/v1/rules/STORY/history?limit=2" + cursor).expect(200);
            assertThat(page.get("items").size()).isLessThanOrEqualTo(2);
            page.get("items")
                    .forEach(e -> events.add(e.get("type").asString() + " "
                            + (e.has("version")
                                    ? e.get("version").asInt()
                                    : e.get("toMode").asString())));
            cursor = page.get("nextCursor").isNull()
                    ? null
                    : "&cursor=" + page.get("nextCursor").asString();
        } while (cursor != null);
        assertThat(events)
                .containsExactly(
                        "VERSION_CREATED 2",
                        "MODE_CHANGED LIVE",
                        "MODE_CHANGED SHADOW",
                        "MODE_CHANGED DRAFT",
                        "VERSION_CREATED 1");
        server.get("/api/v1/rules/NO_SUCH_RULE/history").expectError(404, "NOT_FOUND");
    }

    @Test
    void listsAreFilteredAndPaged() {
        for (int i = 0; i < 5; i++) {
            server.rule("LISTED_" + i, "device.is_new", "REVIEW", i % 2 == 0 ? "SHADOW" : "DRAFT");
        }
        List<String> ids = new ArrayList<>();
        String cursor = "";
        do {
            JsonNode page = server.get("/api/v1/rules?limit=1&mode=SHADOW&mode=LIVE&checkpoint=PAYMENT" + cursor)
                    .expect(200);
            page.get("items").forEach(r -> ids.add(r.get("id").asString()));
            page.get("items").forEach(r -> assertThat(r.has("condition")).isFalse());
            cursor = page.get("nextCursor").isNull()
                    ? null
                    : "&cursor=" + page.get("nextCursor").asString();
        } while (cursor != null);
        assertThat(ids).doesNotHaveDuplicates();
        assertThat(ids.stream().filter(id -> id.startsWith("LISTED")))
                .containsExactly("LISTED_4", "LISTED_2", "LISTED_0");
        assertThat(server.get("/api/v1/rules?checkpoint=ADD_PAYEE").expect(200).get("items"))
                .isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        "/api/v1/rules?mode=PAUSED",
        "/api/v1/rules?checkpoint=LOGIN",
        "/api/v1/rules?limit=0",
        "/api/v1/rules?limit=201",
        "/api/v1/rules?cursor=garbage",
        "/api/v1/rules?cursor=OTk5OTk5OTk5OTk5OTk5OTk5OXxY",
        "/api/v1/rule-sets?cursor=garbage"
    })
    void wrongFiltersAndCursorsAreRefused(String path) {
        server.get(path).expectError(400, "VALIDATION_FAILED");
    }

    @Test
    void validatingSavesNothing() {
        JsonNode bad = server.post("/api/v1/rules/validate", """
                {"id": "TRY", "checkpoint": "PAYMENT", "condition": "distinct_payers(user, 1h) > 20"}""").expect(200);
        assertThat(bad.get("valid").asBoolean()).isFalse();
        assertThat(bad.at("/errors/0/column").asInt()).isEqualTo(17);
        assertThat(bad.at("/errors/0/text").asString()).startsWith("TRY:1:17: error: ");
        assertThat(bad.get("featurePlan").isNull()).isTrue();

        JsonNode good = server.post("/api/v1/rules/validate", "{\"checkpoint\": \"PAYMENT\", \"condition\": \"1 < 2\"}")
                .expect(200);
        assertThat(good.get("valid").asBoolean()).isTrue();
        assertThat(good.at("/warnings/0/code").asString()).isEqualTo("COMPILER_WARNING");

        JsonNode segment = server.post("/api/v1/rules/validate", """
                {"checkpoint": "PAYMENT", "condition": "device.is_new", "segment": "payee.blocklisted"}""").expect(200);
        assertThat(segment.at("/errors/0/field").asString()).isEqualTo("segment");
        assertThat(segment.at("/errors/0/text").asString()).startsWith("RULE:segment:1:1: error: ");

        server.post("/api/v1/rules/validate", "{\"checkpoint\": \"PAYMENT\"}").expectError(400, "VALIDATION_FAILED");
        server.get("/api/v1/rules/TRY").expectError(404, "NOT_FOUND");
    }

    private static <T> List<T> together(int threads, Callable<T> task) throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<T> results = new ArrayList<>();
            for (var future : pool.invokeAll(java.util.Collections.nCopies(threads, task))) {
                results.add(future.get());
            }
            return results;
        }
    }
}
