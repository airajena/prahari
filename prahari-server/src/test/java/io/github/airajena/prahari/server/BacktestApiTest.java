package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Back-tests, B1 to B6 (05 §3.7). What the numbers mean is tested in the core module. */
@ExtendWith(OutputCaptureExtension.class)
@Timeout(60)
class BacktestApiTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String INLINE =
            "{\"inline\": {\"id\": \"TRY_IT\", \"checkpoint\": \"PAYMENT\", \"condition\": \"%s\", \"action\": \"REVIEW\"}}";

    @TempDir
    Path temp;

    private final TestDatabase database = new TestDatabase();
    private final Instant start = Instant.now();
    private Path labels;
    private TestServer server;

    @BeforeEach
    void start() throws Exception {
        labels = Files.createDirectory(temp.resolve("labels"));
        startServer();
    }

    private void startServer() {
        server = TestServer.start(database, temp.resolve("data"), "--prahari.labels-dir=" + labels);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private static String inline(String condition) {
        return INLINE.formatted(condition);
    }

    /** Until now. Prahari's clock can be a little ahead, and what came just before must be in the range. */
    private String request(String rules, String more) throws InterruptedException {
        Thread.sleep(20);
        return "{\"from\": \"%s\", \"to\": \"%s\", \"rules\": [%s]%s}".formatted(start, Instant.now(), rules, more);
    }

    private TestServer.Answer post(String body) {
        return server.post("/api/v1/backtests", body);
    }

    private JsonNode await(String jobId) throws InterruptedException {
        while (true) {
            JsonNode job = server.get("/api/v1/backtests/" + jobId).expect(200);
            if (!List.of("QUEUED", "RUNNING").contains(job.get("status").asString())) {
                return job;
            }
            Thread.sleep(50);
        }
    }

    private JsonNode run(String rules, String more) throws InterruptedException {
        JsonNode queued = post(request(rules, more)).expect(202);
        String jobId = queued.get("jobId").asString();
        JsonNode done = await(jobId);
        assertThat(done.get("status").asString()).as(done.toString()).isEqualTo("SUCCEEDED");
        assertThat(done.get("progressPercent").asInt()).isEqualTo(100);
        return server.get("/api/v1/backtests/" + jobId + "/results").expect(200);
    }

    /** The demo of M10 in small: a new mule rule, tested on traffic with labels. */
    @Test
    void aNewRuleIsTestedOnRecordedTrafficWithLabels() throws Exception {
        server.rule("MANY_PAYERS", "distinct_payers(payee, 1h) >= 3", "REVIEW", "LIVE");
        server.publish();
        StringBuilder file = new StringBuilder("request_id,label,scenario,actor_id,step\n");
        int live = 0;
        for (int i = 0; i < 20; i++) {
            live += server.pay("mule-" + i, "V" + i, "MULE", 500_000).reasons().size();
            server.pay("shop-" + i, "C" + i, "SHOP", 5_000);
            file.append("mule-%d,FRAUD,MONEY_MULE,m1,%d\nshop-%d,HONEST,SMALL_SHOP,,\n".formatted(i, i + 1, i));
        }
        assertThat(live).isEqualTo(17);
        Files.writeString(labels.resolve("labels-1.csv"), file);

        JsonNode results = run(
                "{\"ruleId\": \"MANY_PAYERS\"},"
                        + inline("distinct_payers(payee, 1h) >= 5 && sum(payee, 1h) / count(payee, 1h) > 1000"),
                ", \"labelsFile\": \"labels-1.csv\"");
        assertThat(results.get("replayMode").asString()).isEqualTo("RECOMPUTE");
        assertThat(results.get("requestsReplayed").asInt()).isEqualTo(40);
        assertThat(results.get("labelsUsed").asBoolean()).isTrue();

        JsonNode saved = results.at("/rules/0");
        assertThat(saved.get("ruleId").asString()).isEqualTo("MANY_PAYERS");
        assertThat(saved.get("version").asInt()).isEqualTo(1);
        assertThat(saved.get("fraudCaught").asInt()).as("the same as live").isEqualTo(live);
        assertThat(saved.get("fraudTotal").asInt()).isEqualTo(20);
        assertThat(saved.get("honestAffected").asInt()).isEqualTo(17);
        assertThat(saved.get("counters").toString())
                .isEqualTo("[{\"counter\":\"distinct_payers(payee, 1h) at PAYMENT\",\"source\":\"LIVE\"}]");
        assertThat(saved.get("sampleRequestIds").size()).isEqualTo(20);

        JsonNode candidate = results.at("/rules/1");
        assertThat(candidate.get("version").isNull()).isTrue();
        assertThat(candidate.get("fraudCaught").asInt()).isEqualTo(15);
        assertThat(candidate.get("honestAffected").asInt()).isZero();
        assertThat(candidate.get("counters").toString())
                .contains("{\"counter\":\"sum(payee, 1h) at PAYMENT\",\"source\":\"RECOMPUTED_NOT_LIVE\"}");
        assertThat(candidate.at("/scenarios/0").toString())
                .isEqualTo("{\"scenario\":\"MONEY_MULE\",\"fraud\":true,\"requests\":20,\"matched\":15,"
                        + "\"incidents\":1,\"incidentsCaught\":1}");
        assertThat(results.at("/allRules/matched").asInt()).isEqualTo(34);

        var report = server.get("/api/v1/backtests/" + results.get("jobId").asString() + "/report");
        assertThat(report.status()).isEqualTo(200);
        assertThat(report.raw().headers().firstValue("Content-Type")).hasValue("text/markdown;charset=UTF-8");
        assertThat(report.raw().body())
                .contains("| `TRY_IT` | 15 | 15 (75.00%) | MONEY_MULE 15 (75.00%) | 1 (100.00%) | 0 (0.00%) |  |");
    }

    @Test
    void aRuleIsTestedInItsSegmentAsIfItWereLiveForEveryone() throws Exception {
        for (int i = 0; i < 5; i++) {
            server.pay("r" + i, "U" + i, "P1", 100 * (i + 1));
        }
        server.rule("PARTIAL", "txn.amount >= 2", "REVIEW", "DRAFT");
        server.rollout("PARTIAL", 1, 0, "txn.amount <= 4").expect(200);
        JsonNode results = run("{\"ruleId\": \"PARTIAL\", \"version\": 1}, {\"ruleId\": \"PARTIAL\"}", "");
        assertThat(results.at("/rules/0/matched").asInt()).isEqualTo(4);
        assertThat(results.at("/rules/1/matched").asInt()).isEqualTo(3);
    }

    @Test
    void withoutLabelsThereAreOnlyMatchCounts() throws Exception {
        server.pay("r1", "U1", "P1", 50_000);
        JsonNode results = run(inline("txn.amount > 100"), ", \"replayMode\": \"FACTS\"");
        assertThat(results.get("replayMode").asString()).isEqualTo("FACTS");
        assertThat(results.at("/rules/0/matched").asInt()).isEqualTo(1);
        assertThat(results.at("/rules/0/matchedAmountPaise").asInt()).isEqualTo(50_000);
        assertThat(results.at("/rules/0").has("fraudTotal")).isFalse();
        assertThat(results.get("warnings")).isEmpty();
    }

    /** Fields that no live rule read come from the profile version of that time, not from today's. */
    @Test
    void profilesAreThoseOfTheTimeOfTheDecision() throws Exception {
        database.addProfiles(5, 5, 100_000);
        server.post("/api/v1/profiles/reload", null).expect(200);
        server.pay("then", "U1", "P1", 50_000);
        database.addProfiles(5, 5, 900_000);
        server.post("/api/v1/profiles/reload", null).expect(200);
        server.pay("now", "U1", "P1", 50_000);
        JsonNode results = run(
                inline("profile.user.avg_amount_30d == 1000") + "," + inline("profile.user.avg_amount_30d == 9000"),
                "");
        assertThat(results.at("/rules/0/sampleRequestIds").toString()).isEqualTo("[\"then\"]");
        assertThat(results.at("/rules/1/sampleRequestIds").toString()).isEqualTo("[\"now\"]");
        assertThat(results.get("warnings")).isEmpty();
    }

    @Test
    void aMissingFactFailsAJobThatMayOnlyUseRecordedOnes() throws Exception {
        server.pay("r1", "U1", "P1", 50_000);
        String jobId = post(request(inline("count(device, 1h) >= 1"), ", \"replayMode\": \"FACTS\""))
                .expect(202)
                .get("jobId")
                .asString();
        JsonNode job = await(jobId);
        assertThat(job.get("status").asString()).isEqualTo("FAILED");
        assertThat(job.get("failureMessage").asString()).contains("count(device, 1h, PAYMENT)");
        server.get("/api/v1/backtests/" + jobId + "/results").expectError(409, "JOB_NOT_FINISHED");
        server.get("/api/v1/backtests/" + jobId + "/report").expectError(409, "JOB_NOT_FINISHED");
    }

    @Test
    void badRequestsAreRefused() throws Exception {
        Instant now = Instant.now();
        String rule = inline("device.is_new");
        String range = "\"from\": \"" + now.minusSeconds(60) + "\", \"to\": \"" + now + "\"";
        List<String> bad = new ArrayList<>(List.of(
                "{}",
                "{\"rules\": [" + rule + "]}",
                "{" + range + "}",
                "{" + range + ", \"rules\": []}",
                "{" + range + ", \"rules\": [null]}",
                "{" + range + ", \"rules\": [{}]}",
                "{" + range + ", \"rules\": [{\"version\": 1}]}",
                "{" + range + ", \"rules\": [" + rule.replace("{\"inline\"", "{\"ruleId\": \"A_RULE\", \"inline\"")
                        + "]}",
                "{" + range + ", \"rules\": [" + (rule + ",").repeat(50) + rule + "]}",
                "{" + range + ", \"rules\": [" + rule + "], \"replayMode\": \"RECOMPUTE\"}",
                "{" + range + ", \"rules\": [" + rule.replace("REVIEW", "ALLOW") + "]}",
                "{" + range + ", \"rules\": [" + rule.replace("TRY_IT", "bad id") + "]}",
                "{\"from\": \"yesterday\", \"to\": \"" + now + "\", \"rules\": [" + rule + "]}"));
        for (Instant[] wrong : new Instant[][] {
            {now, now},
            {now, now.minusSeconds(1)},
            {now.minusSeconds(60), now.plusSeconds(60)},
            {now.minus(Duration.ofDays(8)), now},
            {Instant.MIN, now},
            {now, Instant.MAX}
        }) {
            bad.add("{\"from\": \"%s\", \"to\": \"%s\", \"rules\": [%s]}".formatted(wrong[0], wrong[1], rule));
        }
        for (String body : bad) {
            post(body).expectError(400, "VALIDATION_FAILED");
        }

        var broken = post(request(inline("txn.amount > "), ""));
        broken.expectError(422, "RULE_COMPILE_FAILED");
        assertThat(broken.body().at("/error/details/0/ruleId").asString()).isEqualTo("TRY_IT");
        assertThat(broken.body().at("/error/details/0/column").asInt()).isPositive();
        post(request("{\"ruleId\": \"NOT_THERE\"}", "")).expectError(404, "NOT_FOUND");
        server.rule("THERE", "device.is_new", "REVIEW", "DRAFT");
        post(request("{\"ruleId\": \"THERE\", \"version\": 2}", "")).expectError(404, "NOT_FOUND");
        assertThat(database.value("SELECT count(*) FROM backtest_jobs")).isEqualTo("0");
    }

    /** The caller names a file on this computer, so only plain names in one folder may work. */
    @Test
    void aLabelsFileCannotBeAnywhereElse() throws Exception {
        Files.writeString(temp.resolve("outside.csv"), "request_id,label,scenario,actor_id,step\n");
        Files.createDirectories(labels.resolve("folder.csv"));
        for (String name : List.of(
                "../outside.csv",
                "..\\\\outside.csv",
                "sub/labels.csv",
                "/etc/passwd",
                "C:labels.csv",
                "a.csv:stream.csv",
                "..csv",
                ".hidden.csv",
                "labels.txt",
                "labels.csv\\u0000",
                "",
                temp.resolve("outside.csv").toString().replace('\\', '/'))) {
            post(request(inline("device.is_new"), ", \"labelsFile\": \"" + name + "\""))
                    .expectError(400, "VALIDATION_FAILED");
        }
        for (String name : List.of("missing.csv", "folder.csv")) {
            post(request(inline("device.is_new"), ", \"labelsFile\": \"" + name + "\""))
                    .expectError(404, "NOT_FOUND");
        }

        Files.writeString(labels.resolve("other.csv"), "password=hunter2\n");
        String jobId = post(request(inline("device.is_new"), ", \"labelsFile\": \"other.csv\""))
                .expect(202)
                .get("jobId")
                .asString();
        JsonNode job = await(jobId);
        assertThat(job.get("status").asString()).isEqualTo("FAILED");
        assertThat(job.get("failureMessage").asString()).contains("labels file").doesNotContain("hunter2");
    }

    /** Rows that nobody told the worker about, so they wait until something wakes it. */
    private void queueSilently(int jobs) {
        database.run("INSERT INTO backtest_jobs (range_from, range_to, rules, only_recorded_facts, requested_by)"
                + " SELECT now() - interval '1 minute', now(), '["
                + JSON.writeValueAsString(
                        JSON.readTree("{\"ruleId\": \"TRY_IT\", \"version\": null, \"checkpoint\": \"PAYMENT\","
                                + " \"condition\": \"device.is_new\", \"action\": \"REVIEW\"}"))
                + "]', false, 'test' FROM generate_series(1, " + jobs + ")");
    }

    @Test
    void tenJobsMayWaitAndTheyRunOneAfterTheOther() throws Exception {
        queueSilently(10);
        var full = post(request(inline("device.is_new"), ""));
        full.expectError(429, "JOB_QUEUE_FULL");
        assertThat(full.raw().headers().firstValue("Retry-After")).isPresent();

        JsonNode cancelled =
                server.post("/api/v1/backtests/bt_000003/cancel", null).expect(200);
        assertThat(cancelled.get("status").asString()).isEqualTo("CANCELLED");
        JsonNode last = post(request(inline("device.is_new"), "")).expect(202);
        assertThat(last.get("positionInQueue").asInt()).isEqualTo(10);

        assertThat(await(last.get("jobId").asString()).get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(database.value("SELECT count(*) FROM backtest_jobs a JOIN backtest_jobs b"
                        + " ON a.job_id < b.job_id AND a.finished_at > b.started_at"
                        + " WHERE a.status = 'SUCCEEDED' AND b.status = 'SUCCEEDED'"))
                .as("jobs that overlap")
                .isEqualTo("0");

        JsonNode page = server.get("/api/v1/backtests?limit=2&status=SUCCEEDED").expect(200);
        assertThat(page.get("items").valueStream().map(j -> j.get("jobId").asString()))
                .containsExactly("bt_000011", "bt_000010");
        assertThat(server.get("/api/v1/backtests?cursor="
                                + page.get("nextCursor").asString())
                        .expect(200)
                        .get("items")
                        .size())
                .isEqualTo(9);
        server.get("/api/v1/backtests?status=DONE").expectError(400, "VALIDATION_FAILED");
        for (String unknown : List.of("bt_000099", "3", "bt_", "bt_99999999999999999999")) {
            server.get("/api/v1/backtests/" + unknown).expectError(404, "NOT_FOUND");
            server.post("/api/v1/backtests/" + unknown + "/cancel", null).expectError(404, "NOT_FOUND");
        }
    }

    @Test
    void aRunningJobCanBeCancelledAndAFinishedOneStaysAsItIs(CapturedOutput output) throws Exception {
        // It first waits a second, because the newest decisions may not be in the journal yet.
        String jobId = post(request(inline("device.is_new"), ""))
                .expect(202)
                .get("jobId")
                .asString();
        while (!database.value("SELECT status FROM backtest_jobs").equals("RUNNING")) {
            Thread.sleep(5);
        }
        assertThat(server.post("/api/v1/backtests/" + jobId + "/cancel", null)
                        .expect(200)
                        .get("status")
                        .asString())
                .isEqualTo("CANCELLED");
        while (!output.toString().contains("\"event\":\"backtest_finished\",\"msg\":\"" + jobId + " cancelled")) {
            Thread.sleep(20);
        }
        assertThat(server.get("/api/v1/backtests/" + jobId)
                        .expect(200)
                        .get("status")
                        .asString())
                .isEqualTo("CANCELLED");

        String second = run(inline("device.is_new"), "").get("jobId").asString();
        assertThat(server.post("/api/v1/backtests/" + second + "/cancel", null)
                        .expect(200)
                        .get("status")
                        .asString())
                .isEqualTo("SUCCEEDED");
        assertThat(output.toString())
                .contains("\"action\":\"backtest.start\",\"target\":\"backtest " + jobId)
                .contains("\"action\":\"backtest.cancel\",\"target\":\"backtest " + jobId)
                .doesNotContain("device.is_new");
    }

    /** FM-BT-4. */
    @Test
    void aRestartFailsTheRunningJobAndGoesOnWithTheWaitingOnes() throws Exception {
        server.pay("r1", "U1", "P1", 50_000);
        queueSilently(2);
        database.run("UPDATE backtest_jobs SET status = 'RUNNING', started_at = now() WHERE job_id = 1");
        server.close();
        startServer();
        JsonNode interrupted = server.get("/api/v1/backtests/bt_000001").expect(200);
        assertThat(interrupted.get("status").asString()).isEqualTo("FAILED");
        assertThat(interrupted.get("failureMessage").asString()).containsIgnoringCase("interrupted by a restart");
        assertThat(await("bt_000002").get("status").asString()).isEqualTo("SUCCEEDED");
    }
}
