package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledBackfill;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.journal.JournaledEvent;
import io.github.airajena.prahari.core.replay.ReplayCheck;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * Backfills, V2-3 and V2-4 (05 §5), and the check before a rule goes LIVE. That the values are right is tested in
 * the core module. A backfill waits 15 seconds after the publish, so there are few tests here, with much in each.
 */
@Timeout(120)
class BackfillApiTest {

    private static final String MULE = "distinct_payers(payee, 24h) >= 5 && failed_count(payee, 1h) == 0";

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

    private TestServer.Answer backfill(String ruleId) {
        return server.post("/api/v1/backfills", "{\"ruleId\": \"" + ruleId + "\"}");
    }

    private JsonNode await(String jobId) throws InterruptedException {
        while (true) {
            JsonNode job = server.get("/api/v1/backfills/" + jobId).expect(200);
            if (!List.of("QUEUED", "RUNNING").contains(job.get("status").asString())) {
                return job;
            }
            Thread.sleep(50);
        }
    }

    private void payments(int count) {
        for (int i = 0; i < count; i++) {
            server.pay("before-" + i, "V" + i, "MULE", 500_000);
        }
    }

    /** The demo of M17: the rule catches the mule at once, not a day later. */
    @Test
    void aRuleGoesLiveWithCountersThatKnowThePast() throws Exception {
        server.rule("OTHER", "count(user, 1h) >= 100", "REVIEW", "LIVE");
        server.publish();
        payments(6);

        server.rule("MULE", MULE, "BLOCK", "DRAFT");
        backfill("MULE").expectError(409, "RULE_NOT_PUBLISHED");
        backfill("NO_SUCH_RULE").expectError(404, "NOT_FOUND");
        server.post("/api/v1/backfills", "{}").expectError(400, "VALIDATION_FAILED");
        server.get("/api/v1/backfills/bf_000001").expectError(404, "NOT_FOUND");
        server.mode("MULE", "SHADOW").expect(200);
        server.mode("MULE", "LIVE").expectError(409, "BACKFILL_REQUIRED");

        server.publish();
        server.mode("MULE", "LIVE").expectError(409, "BACKFILL_REQUIRED");
        assertThat(server.pay("cold", "V6", "MULE", 500_000).reasons()).isEmpty();
        assertThat(server.mode("OTHER", "SHADOW").expect(200).get("mode").asString())
                .isEqualTo("SHADOW");

        JsonNode queued = backfill("MULE").expect(202);
        assertThat(queued.get("counters").toString())
                .isEqualTo("[{\"function\":\"failed_count\",\"entity\":\"payee\",\"window\":\"1h\","
                        + "\"checkpoint\":null},{\"function\":\"distinct_payers\",\"entity\":\"payee\","
                        + "\"window\":\"24h\",\"checkpoint\":\"PAYMENT\"}]");
        JsonNode done = await(queued.get("jobId").asString());
        assertThat(done.get("status").asString()).as(done.toString()).isEqualTo("SUCCEEDED");
        assertThat(done.get("keysFilled").asInt()).as("one payee, one counter").isEqualTo(1);
        assertThat(done.get("eventsProcessed").asInt()).isEqualTo(7);

        JsonNode nothing = backfill("MULE").expect(200);
        assertThat(nothing.get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(nothing.get("counters").size()).isZero();
        assertThat(nothing.get("jobId").isNull()).isTrue();

        server.mode("MULE", "LIVE").expect(200);
        server.publish();
        Decision caught = server.pay("warm", "V7", "MULE", 500_000);
        assertThat(caught.reasons()).containsExactly("MULE");

        RuleSetHistory history = server.history();
        server.close();
        ReplayCheck.Report check = ReplayCheck.run(data.resolve("journal"), history);
        assertThat(check.isComplete()).as(check.toString()).isTrue();
        assertThat(backfills()).hasSize(1);

        server = TestServer.start(database, data);
        assertThat(server.pay("after the restart", "V8", "MULE", 500_000).reasons())
                .containsExactly("MULE");
        backfill("MULE").expect(200);
    }

    private List<JournaledEvent> backfills() throws Exception {
        List<JournaledEvent> found = new ArrayList<>();
        new JournalReader(data.resolve("journal")).read(new JournalReader.Visitor() {
            @Override
            public void decision(JournaledDecision decision) {}

            @Override
            public void other(JournaledEvent event) {
                if (event instanceof JournaledBackfill) {
                    found.add(event);
                }
            }
        });
        return found;
    }

    /** The first job outlives a restart. The next one is about a counter that goes away before it can begin. */
    @Test
    void aJobBeginsAgainAfterARestartAndFailsIfTheCounterIsGone() throws Exception {
        payments(6);
        server.rule("MULE", MULE, "BLOCK", "SHADOW");
        server.publish();
        String first = backfill("MULE").expect(202).get("jobId").asString();
        server.close();
        server = TestServer.start(database, data);
        assertThat(await(first).get("status").asString()).isEqualTo("SUCCEEDED");
        server.mode("MULE", "LIVE").expect(200);
        server.publish();
        assertThat(server.pay("warm", "V7", "MULE", 500_000).reasons()).containsExactly("MULE");

        server.rule("GONE", "sum(payee, 24h) > 1000", "REVIEW", "SHADOW");
        server.publish();
        String second = backfill("GONE").expect(202).get("jobId").asString();
        server.mode("GONE", "DISABLED").expect(200);
        server.publish();
        JsonNode failed = await(second);
        assertThat(failed.get("status").asString()).isEqualTo("FAILED");
        assertThat(failed.get("failureMessage").asString()).contains("does not use sum(payee, 24h, PAYMENT)");
        assertThat(failed.get("finishedAt").isNull()).isFalse();
    }

    @Test
    void onlySoManyBackfillsWait() {
        server.rule("MULE", MULE, "BLOCK", "SHADOW");
        server.publish();
        int accepted = 0;
        TestServer.Answer answer = backfill("MULE");
        while (answer.status() == 202) {
            accepted++;
            answer = backfill("MULE");
        }
        answer.expectError(429, "JOB_QUEUE_FULL");
        assertThat(accepted).as("ten wait and one may run").isBetween(10, 11);
    }

    /** Whoever cannot wait may take the risk. A rule without counters has none. */
    @Test
    void theCheckCanBeSkipped() {
        server.rule("PLAIN", "txn.amount > 100", "BLOCK", "SHADOW");
        server.mode("PLAIN", "LIVE").expect(200);
        server.rule("MULE", MULE, "BLOCK", "SHADOW");
        server.post("/api/v1/rules/MULE/mode", "{\"mode\": \"LIVE\", \"skipBackfill\": false}")
                .expectError(409, "BACKFILL_REQUIRED");
        server.post("/api/v1/rules/MULE/mode", "{\"mode\": \"LIVE\", \"skipBackfill\": true}")
                .expect(200);
    }
}
