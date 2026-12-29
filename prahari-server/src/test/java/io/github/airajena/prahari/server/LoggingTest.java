package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.pattern.ThrowableProxyConverter;
import ch.qos.logback.classic.spi.LoggingEvent;
import io.github.airajena.prahari.core.FaultHooks;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import prahari.grpc.v1.Action;
import prahari.grpc.v1.Checkpoint;
import prahari.grpc.v1.DecideRequest;
import prahari.grpc.v1.DecisionServiceGrpc;
import prahari.grpc.v1.DecisionServiceGrpc.DecisionServiceBlockingStub;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** What Prahari logs and how (11 §4). */
@ExtendWith(OutputCaptureExtension.class)
class LoggingTest {

    private static final JsonMapper JSON = new JsonMapper();

    @TempDir
    Path temp;

    /** Closing a server leaves its log file open, and Windows does not delete open files. */
    @AfterEach
    void closeLogFile() {
        ((LoggerContext) LoggerFactory.getILoggerFactory()).stop();
    }

    private static JsonNode line(String logger, String message, Throwable cause, KeyValuePair... details) {
        LoggerContext context = new LoggerContext();
        LoggingEvent event = new LoggingEvent("", context.getLogger(logger), Level.WARN, message, cause, null);
        event.setMDCPropertyMap(Map.of("traceId", "abc", "other", "x"));
        for (KeyValuePair detail : details) {
            event.addKeyValuePair(detail);
        }
        ThrowableProxyConverter stackTraces = new ThrowableProxyConverter();
        stackTraces.start();
        String text = new JsonLogFormat(stackTraces).format(event);
        assertThat(text).endsWith("\n");
        assertThat(text.strip()).doesNotContain("\n");
        return JSON.readTree(text);
    }

    @Test
    void aMessageOfPrahariIsSplitIntoEventAndText() {
        JsonNode line = line(
                "io.github.airajena.prahari.server.X",
                "disk_full: \"C:\\data\": 0 bytes\nleft",
                null,
                new KeyValuePair("bytes", 0),
                new KeyValuePair("details", Map.of("a", List.of(1, 2))));
        assertThat(line.get("event").asString()).isEqualTo("disk_full");
        assertThat(line.get("msg").asString()).isEqualTo("\"C:\\data\": 0 bytes\nleft");
        assertThat(line.get("level").asString()).isEqualTo("WARN");
        assertThat(line.get("logger").asString()).isEqualTo("io.github.airajena.prahari.server.X");
        assertThat(line.get("thread").asString())
                .isEqualTo(Thread.currentThread().getName());
        assertThat(line.get("ts").asString()).matches("20\\d\\d-\\d\\d-\\d\\dT[0-9:.]+Z");
        assertThat(line.get("traceId").asString()).isEqualTo("abc");
        assertThat(line.get("bytes").asInt()).isZero();
        assertThat(line.at("/details/a/1").asInt()).isEqualTo(2);
        assertThat(line.has("other")).isFalse();
        assertThat(line.has("stackTrace")).isFalse();
    }

    @Test
    void aMessageOfALibraryStaysAsItIs() {
        JsonNode line = line("org.example.Library", "error: it broke", new IllegalStateException("why"));
        assertThat(line.has("event")).isFalse();
        assertThat(line.get("msg").asString()).isEqualTo("error: it broke");
        assertThat(line.get("stackTrace").asString())
                .startsWith("java.lang.IllegalStateException: why")
                .contains("LoggingTest");
    }

    @Test
    void anEventMayStandAlone() {
        JsonNode line = line("io.github.airajena.prahari.server.X", "postgres_up", null);
        assertThat(line.get("event").asString()).isEqualTo("postgres_up");
        assertThat(line.get("msg").asString()).isEqualTo("postgres_up");
    }

    @Test
    void everyLineOfARunIsJsonOnTheConsoleAndInTheFile(CapturedOutput output) throws Exception {
        Path file = temp.resolve("logs/prahari.log");
        try (TestServer server =
                TestServer.start(new TestDatabase(), temp.resolve("data"), "--logging.file.name=" + file)) {
            server.rule("COUNTS", "count(user, 1h) >= 98765", "BLOCK", "LIVE");
            server.publish();
            server.post("/api/v1/rule-sets", "{\"config\": {\"timeLimitMs\": 0}}")
                    .expect(400);
        }
        List<JsonNode> console = output.getOut()
                .lines()
                .dropWhile(line -> !line.startsWith("{")) // Testcontainers, before Prahari starts
                .map(JSON::readTree)
                .toList();
        List<JsonNode> inFile =
                Files.readAllLines(file).stream().map(JSON::readTree).toList();
        for (List<JsonNode> lines : List.of(console, inFile)) {
            assertThat(lines)
                    .extracting(line -> line.path("event").asString(""))
                    .contains(
                            "first_start",
                            "recovery_phase_done",
                            "recovery_done",
                            "decision_port_open",
                            "started",
                            "ruleset_published",
                            "ruleset_cold_counters",
                            "audit");
        }
        JsonNode published = inFile.stream()
                .filter(line -> line.path("event").asString("").equals("ruleset_published"))
                .findFirst()
                .orElseThrow();
        assertThat(published.get("ruleSetVersion").asInt()).isEqualTo(2);
        assertThat(published.get("liveRules").asInt()).isEqualTo(1);
        assertThat(published.get("actor").asString()).isEqualTo("tester");
        assertThat(published.get("traceId").asString()).matches("[0-9a-f]{16}");
        assertThat(inFile.toString()).doesNotContain("98765");
    }

    @Test
    void theDevProfileShowsPlainText(CapturedOutput output) {
        Path file = temp.resolve("prahari.log");
        System.clearProperty("CONSOLE_LOG_STRUCTURED_FORMAT"); // left behind by an earlier server in this JVM
        TestServer.start(
                        new TestDatabase(),
                        temp.resolve("data"),
                        "--spring.profiles.active=dev",
                        "--logging.file.name=" + file)
                .close();
        assertThat(output.getOut()).contains("decision_port_open: ").doesNotContain("\"event\"");
        assertThat(file).content().contains("\"event\":\"decision_port_open\"");
    }

    /** Someone could send broken requests all day. */
    @Test
    void aFloodOfProblemsIsLoggedOnce(CapturedOutput output) throws Exception {
        FaultHooks broken = new FaultHooks() {
            @Override
            public void beforeShardOffer(int shardId) {
                throw new IllegalStateException("asked for by the test");
            }
        };
        try (TestServer server = TestServer.start(new TestDatabase(), temp.resolve("data"), broken)) {
            ManagedChannel channel = Grpc.newChannelBuilder(server.target(), InsecureChannelCredentials.create())
                    .build();
            try {
                var prahari = DecisionServiceGrpc.newBlockingStub(channel);
                DecideRequest payment = DecideRequest.newBuilder()
                        .setRequestId("same")
                        .setCheckpoint(Checkpoint.CHECKPOINT_PAYMENT)
                        .setUserId("U1")
                        .setDeviceId("D1")
                        .setPayeeId("P1")
                        .setAmountPaise(1)
                        .build();
                assertThat(prahari.decide(payment).getAction()).isEqualTo(Action.ACTION_ALLOW); // no rule, no shard
                server.rule("COUNTS", "count(user, 1h) >= 5", "BLOCK", "LIVE");
                server.publish();
                for (int i = 0; i < 20; i++) {
                    server.send("GET", "/api/v1/rules", null, "wrong").expect(401);
                    DecideRequest.Builder next = payment.toBuilder().setAmountPaise(2);
                    refused(prahari, next.build(), Status.Code.ALREADY_EXISTS);
                    refused(prahari, next.setRequestId("new" + i).build(), Status.Code.INTERNAL);
                }
            } finally {
                channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            }
        }
        for (String event : List.of("admin_auth_failed", "idempotency_conflict", "decision_failed")) {
            assertThat(output.getOut().lines().filter(line -> line.contains("\"event\":\"" + event)))
                    .as(event)
                    .hasSize(1);
        }
        assertThat(output.getOut())
                .contains("\"requestId\":\"same\"", "\"requestId\":\"new0\"", "IllegalStateException: asked for by");
    }

    private static void refused(DecisionServiceBlockingStub prahari, DecideRequest request, Status.Code why) {
        StatusRuntimeException refusal =
                catchThrowableOfType(StatusRuntimeException.class, () -> prahari.decide(request));
        assertThat(refusal.getStatus().getCode()).isEqualTo(why);
    }

    @Test
    void theLimitIsPerInstance() {
        LogLimit limit = new LogLimit();
        assertThat(limit.allows()).isTrue();
        assertThat(limit.allows()).isFalse();
        assertThat(new LogLimit().allows()).isTrue();
    }
}
