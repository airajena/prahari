package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.journal.JournaledEvent;
import io.github.airajena.prahari.core.journal.JournaledOutcome;
import io.github.airajena.prahari.sim.SimulatorCli;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** A real Kafka tells a real server what became of payments (08 TS-17c, TS-17d). */
@Timeout(300)
@ExtendWith(OutputCaptureExtension.class)
class OutcomeFeedTest {

    @TempDir
    Path data;

    private TestKafka kafka;
    private TestDatabase database;
    private TestServer server;

    @BeforeEach
    void start() throws Exception {
        kafka = new TestKafka();
        database = new TestDatabase();
        server = TestServer.start(database, data, TestKafka.setting());
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
        if (kafka != null) {
            kafka.close();
        }
    }

    private static String json(String outcome, String user, String payee, long paise, Duration ago) {
        return """
                {"requestId": "r-%s-%s", "outcome": "%s", "eventTime": "%s", "userId": "%s", "deviceId": "D-%s",
                 "payeeId": "%s", "amountPaise": %d, "somethingNew": true}""".formatted(user, payee, outcome, Instant.now().minus(ago), user, user, payee, paise);
    }

    private void tell(String outcome, String user, String payee, long paise, Duration ago) throws Exception {
        kafka.send(user, json(outcome, user, payee, paise, ago));
        kafka.flush();
    }

    private double metric(String name) {
        return server.send("GET", "/actuator/prometheus", null, null)
                .raw()
                .body()
                .lines()
                .filter(line -> line.startsWith(name) && !line.startsWith("#"))
                .mapToDouble(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)))
                .sum();
    }

    private static void await(String what, BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!done.getAsBoolean()) {
            assertThat(System.nanoTime()).as("waiting for " + what).isLessThan(deadline);
            Thread.sleep(20);
        }
    }

    private void awaitOutcomes(int count) throws InterruptedException {
        await(count + " outcomes", () -> metric("prahari_outcome_events_total") >= count);
        assertThat(metric("prahari_outcome_events_total")).isEqualTo(count);
    }

    /** The simulator plays the payment system (10 §9.5). */
    @Test
    void theSimulatorTellsWhatBecameOfItsPayments(@TempDir Path temp) throws Exception {
        SimulatorCli.main(("run --seed 42 --users 2000 --rate 300 --duration 5s --mix card_testing=20 --report-delay 1s"
                        + " --target " + server.target() + " --outcomes " + TestKafka.servers()
                        + " --out " + temp.resolve("run") + " --labels-dir " + temp.resolve("labels"))
                .split(" "));
        await("all results", () -> outcomesOf(EventType.SUCCESS, EventType.FAILED) == paymentsOf(data));
        assertThat(outcomesOf(EventType.FAILED)).isPositive();
        assertThat(outcomesOf(EventType.CHARGEBACK)).isPositive();
        assertThat(outcomesOf(EventType.FRAUD_CONFIRMED)).isPositive();
        assertThat(metric("prahari_outcomes_dlq_total")).isZero();
        assertThat(metric("prahari_blocklist_entries")).isPositive();
    }

    private long outcomesOf(EventType... types) {
        return outcomes(data).stream()
                .filter(o -> List.of(types).contains(o.outcome().type()))
                .count();
    }

    private static long paymentsOf(Path data) {
        AtomicLong payments = new AtomicLong();
        read(data, decision -> {
            if (decision.request().checkpoint() == Checkpoint.PAYMENT) {
                payments.incrementAndGet();
            }
        });
        return payments.get();
    }

    @Test
    void rulesCountWhatBecameOfPayments() throws Exception {
        server.rule("KEEPS_FAILING", "failed_count(user, 1h) == 2", "CHALLENGE", "LIVE");
        server.rule("PAID_A_LOT", "success_sum(payee, 24h) == 300.50", "REVIEW", "LIVE");
        server.rule("CHARGED_BACK", "chargeback_count(payee, 24h) >= 1", "BLOCK", "LIVE");
        server.publish();
        assertThat(server.pay("before", "U1", "P1", 100).reasons()).isEmpty();

        tell("FAILED", "U1", "P1", 100, Duration.ZERO);
        tell("FAILED", "U1", "P2", 100, Duration.ofMinutes(5));
        tell("SUCCESS", "U2", "P3", 10_050, Duration.ZERO);
        tell("SUCCESS", "U3", "P3", 20_000, Duration.ZERO);
        tell("CHARGEBACK", "U4", "P4", 500, Duration.ofHours(6));
        tell("FRAUD_CONFIRMED", "U5", "P5", 500, Duration.ofDays(3));
        awaitOutcomes(6);

        assertThat(server.pay("a", "U1", "P9", 100).reasons()).containsExactly("KEEPS_FAILING");
        assertThat(server.pay("b", "U9", "P3", 100).reasons()).containsExactly("PAID_A_LOT");
        assertThat(server.pay("c", "U9", "P4", 100).reasons()).containsExactly("CHARGED_BACK");
        for (String type : List.of("FAILED", "SUCCESS", "CHARGEBACK", "FRAUD_CONFIRMED")) {
            assertThat(metric("prahari_outcome_events_total{type=\"" + type + "\""))
                    .as(type)
                    .isPositive();
        }
        assertThat(metric("prahari_outcomes_too_old_total"))
                .as("three days old")
                .isEqualTo(1);
        await("no lag", () -> metric("prahari_outcome_consumer_lag_records") == 0);
    }

    /** FR-55. A chargeback that is hours late is in the windows it happened in, and in no other. */
    @Test
    void aLateOutcomeGoesWhereItHappened() throws Exception {
        server.rule("LAST_HOUR", "chargeback_count(payee, 1h) >= 1", "REVIEW", "LIVE");
        server.rule("LAST_DAY", "chargeback_count(payee, 24h) >= 1", "CHALLENGE", "LIVE");
        server.publish();
        tell("CHARGEBACK", "U1", "P1", 500, Duration.ofHours(5));
        tell("CHARGEBACK", "U1", "P2", 500, Duration.ofMinutes(20));
        tell("CHARGEBACK", "U1", "P3", 500, Duration.ofHours(27));
        awaitOutcomes(3);

        assertThat(server.pay("a", "U2", "P1", 100).reasons()).containsExactly("LAST_DAY");
        assertThat(server.pay("b", "U2", "P2", 100).reasons()).containsExactlyInAnyOrder("LAST_DAY", "LAST_HOUR");
        assertThat(server.pay("c", "U2", "P3", 100).reasons()).isEmpty();
        assertThat(metric("prahari_outcomes_too_old_total")).isEqualTo(1);
    }

    /** FR-54, and what an admin can do about a mistake. */
    @Test
    void aConfirmedFraudBlocksTheNextPayment() throws Exception {
        server.rule("KNOWN_BAD", "device.blocklisted || payee.blocklisted", "BLOCK", "LIVE");
        server.publish();
        assertThat(server.pay("before", "U1", "P1", 100).action()).isEqualTo(DecisionAction.ALLOW);

        tell("FRAUD_CONFIRMED", "U1", "P1", 100, Duration.ofDays(2));
        awaitOutcomes(1);
        assertThat(server.pay("device", "U1", "P7", 100).action()).isEqualTo(DecisionAction.BLOCK);
        assertThat(server.pay("payee", "U7", "P1", 100).action()).isEqualTo(DecisionAction.BLOCK);
        assertThat(server.pay("other", "U7", "P7", 100).action()).isEqualTo(DecisionAction.ALLOW);
        assertThat(metric("prahari_blocklist_entries")).isEqualTo(2);

        var list = server.get("/api/v1/blocklist?kind=PAYEE").expect(200).at("/items");
        assertThat(list.size()).isEqualTo(1);
        assertThat(list.at("/0/id").asString()).isEqualTo("P1");
        assertThat(list.at("/0/requestId").asString()).isEqualTo("r-U1-P1");
        String entry = "/api/v1/blocklist/" + list.at("/0/entryId").asString();
        server.send("DELETE", entry, null, TestServer.KEY).expect(200);
        server.send("DELETE", entry, null, TestServer.KEY).expectError(404, "NOT_FOUND");
        server.send("DELETE", "/api/v1/blocklist/nobody", null, TestServer.KEY).expectError(404, "NOT_FOUND");
        assertThat(server.pay("payee2", "U7", "P1", 100).action()).isEqualTo(DecisionAction.ALLOW);

        // The same fraud again, such as after a crash, does not undo the removal. Another one does.
        tell("FRAUD_CONFIRMED", "U1", "P1", 100, Duration.ZERO);
        awaitOutcomes(2);
        assertThat(server.pay("payee3", "U7", "P1", 100).action()).isEqualTo(DecisionAction.ALLOW);
        tell("FRAUD_CONFIRMED", "U2", "P1", 100, Duration.ZERO);
        awaitOutcomes(3);
        assertThat(server.pay("payee4", "U7", "P1", 100).action()).isEqualTo(DecisionAction.BLOCK);

        server.close();
        server = TestServer.start(database, data, TestKafka.setting());
        assertThat(server.pay("restarted", "U1", "P7", 100).action()).isEqualTo(DecisionAction.BLOCK);
        assertThat(server.get("/api/v1/blocklist?limit=2")
                        .expect(200)
                        .at("/nextCursor")
                        .asString())
                .isNotEmpty();
        assertThat(server.get("/api/v1/blocklist?id=D-U1")
                        .expect(200)
                        .at("/items")
                        .size())
                .isEqualTo(1);
        server.get("/api/v1/blocklist?kind=USER").expectError(400, "VALIDATION_FAILED");
    }

    /** FM-KFK-2. */
    @Test
    void anUnusableMessageIsPutAsideAndTheNextOneCounts() throws Exception {
        List<String> bad = List.of(
                "not JSON",
                "[]",
                json("SUCCESS", "U1", "P1", 100, Duration.ofHours(-1)),
                json("REFUNDED", "U1", "P1", 100, Duration.ZERO),
                json("SUCCESS", "U 1", "P1", 100, Duration.ZERO),
                json("SUCCESS", "U1", "P1", 0, Duration.ZERO),
                "{\"outcome\": \"SUCCESS\"}");
        for (String message : bad) {
            kafka.send("U1", message);
        }
        tell("SUCCESS", "U1", "P1", 100, Duration.ZERO);
        awaitOutcomes(1);
        assertThat(TestKafka.deadLetters(bad.size())).containsExactlyElementsOf(bad);
        assertThat(metric("prahari_outcomes_dlq_total")).isEqualTo(bad.size());

        // After a last message that is bad, Kafka knows more than the journal, so it is not put aside again.
        kafka.send("U1", "also bad");
        kafka.flush();
        await("one more", () -> metric("prahari_outcomes_dlq_total") == bad.size() + 1);
        await("Kafka knows", () -> committedSum() == bad.size() + 2);
        server.close();
        server = TestServer.start(database, data, TestKafka.setting());
        tell("SUCCESS", "U1", "P1", 100, Duration.ZERO);
        awaitOutcomes(1);
        assertThat(metric("prahari_outcomes_dlq_total")).isZero();
    }

    private static long committedSum() {
        try {
            long sum = 0;
            for (int partition = 0; partition < TestKafka.PARTITIONS; partition++) {
                sum += TestKafka.committed(partition);
            }
            return sum;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** FM-KFK-1. Pausing the container looks like a machine that stopped answering. */
    @Test
    void decisionsGoOnWithoutKafka(CapturedOutput output) throws Exception {
        server.rule("FAILED_BEFORE", "failed_count(user, 24h) >= 1", "CHALLENGE", "LIVE");
        server.publish();
        tell("FAILED", "U1", "P1", 100, Duration.ZERO);
        awaitOutcomes(1);

        var docker = TestKafka.container().getDockerClient();
        String id = TestKafka.container().getContainerId();
        docker.pauseContainerCmd(id).exec();
        try {
            for (int i = 0; i < 50; i++) {
                assertThat(server.pay("p" + i, "U1", "P1", 100).reasons()).containsExactly("FAILED_BEFORE");
                Thread.sleep(20);
            }
            kafka.send("U2", json("FAILED", "U2", "P1", 100, Duration.ZERO)); // the producer waits, too
            await("the log to say so", () -> output.getOut().contains("outcome_feed_waits"));
        } finally {
            docker.unpauseContainerCmd(id).exec();
        }
        kafka.flush();
        awaitOutcomes(2);
        assertThat(server.pay("after", "U2", "P1", 100).reasons()).containsExactly("FAILED_BEFORE");
    }

    /** FM-KFK-1 at the start, and FM-PG-3 while a fraud waits for its entry. */
    @Test
    void theServerStartsWithoutKafkaAndWaitsForPostgres() throws Exception {
        server.close();
        server = TestServer.start(database, data, "--prahari.outcomes.bootstrap-servers=127.0.0.1:1");
        assertThat(server.pay("a", "U1", "P1", 100).action()).isEqualTo(DecisionAction.ALLOW);
        server.close();

        server = TestServer.start(database, data, TestKafka.setting());
        server.rule("KNOWN_BAD", "device.blocklisted", "BLOCK", "LIVE");
        server.publish();
        database.run("ALTER TABLE blocklist_entries RENAME TO gone");
        tell("FRAUD_CONFIRMED", "U1", "P1", 100, Duration.ZERO);
        Thread.sleep(1_500);
        assertThat(metric("prahari_outcome_events_total")).isZero();
        database.run("ALTER TABLE gone RENAME TO blocklist_entries");
        awaitOutcomes(1);
        assertThat(server.pay("b", "U1", "P2", 100).action()).isEqualTo(DecisionAction.BLOCK);
    }

    /** Kafka hears of an outcome only once it is on disk, and the journal has the whole message. */
    @Test
    void theJournalHasEveryOutcomeAndKafkaHearsOfItLater() throws Exception {
        for (int i = 0; i < 300; i++) {
            kafka.send("U" + i, json("SUCCESS", "U" + i, "P1", 100 + i, Duration.ofSeconds(i)));
        }
        kafka.flush();
        awaitOutcomes(300);
        await("Kafka knows", () -> committedSum() == 300);
        server.close();
        server = null;
        List<JournaledOutcome> written = outcomes(data);
        assertThat(written).hasSize(300);
        assertThat(written).allSatisfy(o -> {
            assertThat(o.outcome().amountPaise())
                    .isEqualTo(100 + Integer.parseInt(o.outcome().userId().substring(1)));
            assertThat(o.outcome().eventMicros()).isLessThanOrEqualTo(o.receiveMicros());
        });
    }

    static List<JournaledOutcome> outcomes(Path data) {
        List<JournaledOutcome> found = new ArrayList<>();
        read(data, new JournalReader.Visitor() {
            @Override
            public void decision(JournaledDecision decision) {}

            @Override
            public void other(JournaledEvent event) {
                if (event instanceof JournaledOutcome outcome) {
                    found.add(outcome);
                }
            }
        });
        return found;
    }

    private static void read(Path data, JournalReader.Visitor visitor) {
        try {
            new JournalReader(data.resolve("journal")).read(visitor);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
