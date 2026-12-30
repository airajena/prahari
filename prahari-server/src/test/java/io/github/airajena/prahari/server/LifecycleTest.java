package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.Fallback;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthGrpc;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.TimeZone;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.DockerClientFactory;
import prahari.grpc.v1.DecideRequest;
import prahari.grpc.v1.DecisionServiceGrpc;

/** Starting, restarting and living without Postgres (design doc §13, 07 §6). */
class LifecycleTest {

    @TempDir
    Path data;

    private final TestDatabase database = new TestDatabase();

    @Test
    void aRestartKeepsRulesProfilesCountersAndAnswers() {
        TestServer.start(database, data).close(); // creates the tables
        long profiles = database.addProfiles(10, 5, 10_000);
        Decision third;
        try (TestServer server = TestServer.start(database, data)) {
            server.rule("THIRD", "count(user, 24h) >= 2", "REVIEW", "LIVE");
            assertThat(server.engine().profiles().version())
                    .as("without an active version, the newest one is used")
                    .isEqualTo(profiles);
            server.publish(); // 2
            server.post("/api/v1/rule-sets", null).expect(201); // 3
            server.post("/api/v1/rule-sets/2/rollback", null).expect(201); // 4
            server.pay("r1", "U1", "P1", 100);
            server.pay("r2", "U1", "P1", 100);
            third = server.pay("r3", "U1", "P1", 100);
            assertThat(third.reasons()).containsExactly("THIRD");
            database.addProfiles(3, 1, 10_000); // arrives, but nobody asks for a reload
        }
        try (TestServer server = TestServer.start(database, data)) {
            assertThat(server.engine().ruleSet().version()).isEqualTo(4);
            assertThat(server.engine().ruleSet().config().timeLimit().toMillis())
                    .isEqualTo(200);
            assertThat(server.engine().profiles().version()).isEqualTo(profiles);
            Decision again = server.pay("r3", "U1", "P1", 100);
            assertThat(again.idempotentReplay()).isTrue();
            assertThat(again.decisionId()).isEqualTo(third.decisionId());
            assertThat(server.pay("r4", "U1", "P1", 100).reasons()).containsExactly("THIRD");
            var health = server.get("/api/v1/health").expect(200);
            assertThat(health.at("/recovery/state").asString()).isEqualTo("DONE");
            assertThat(health.at("/ruleSetVersion").asLong()).isEqualTo(4);
            assertThat(health.at("/profileVersion").asLong()).isEqualTo(profiles);
        }
    }

    @Test
    void aJournalWithoutItsDatabaseIsNotMixedWithAnotherOne() {
        try (TestServer server = TestServer.start(database, data)) {
            server.pay("r1", "U1", "P1", 100);
        }
        assertThatThrownBy(() -> TestServer.start(new TestDatabase(), data).close())
                .hasMessageContaining("Is this the right database for this data directory?");
    }

    /** The journal stores a feature's number, so rules whose numbering changed must not be used. */
    @Test
    void aRuleSetWhoseFeaturesAreNumberedDifferentlyIsNotUsed() {
        try (TestServer server = TestServer.start(database, data)) {
            server.rule("ONE", "count(user, 1h) > 5", "REVIEW", "LIVE");
            server.publish(); // 2
            server.publish(); // 3
        }
        database.run("UPDATE rule_sets SET feature_table = '[\"other\"]' WHERE rule_set_version = 2");
        try (TestServer server = TestServer.start(database, data)) {
            assertThat(server.engine().ruleSet().version())
                    .as("2 is only history")
                    .isEqualTo(3);
        }
        database.run("UPDATE rule_sets SET feature_table = '[\"other\"]' WHERE rule_set_version = 3");
        assertThatThrownBy(() -> TestServer.start(database, data).close())
                .hasMessageContaining("cannot use the newest rule set 3: its features are numbered differently now");
    }

    @Test
    void startsOnAComputerWhoseTimeZoneNamePostgresDoesNotKnow() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Calcutta"));
        try (TestServer server = TestServer.start(database, data)) {
            server.get("/api/v1/health").expect(200);
        } finally {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        }
    }

    @Test
    void whileStartingOnlyHealthAnswers() throws Exception {
        TestServer.start(database, data).close(); // creates the tables
        int port = freePort();
        int decisions = freePort();
        TestServer starting = TestServer.at(port);
        try (Connection blocker = database.connect();
                Statement statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.execute("LOCK TABLE rule_sets IN ACCESS EXCLUSIVE MODE"); // holds up the start
            var context = CompletableFuture.supplyAsync(() -> PrahariServer.start(TestServer.arguments(
                    database.url(), data, "--server.port=" + port, "--prahari.decision-port=" + decisions)));
            while (!isOpen(port)) {
                assertThat(context).isNotDone();
                Thread.sleep(20);
            }
            var health = starting.send("GET", "/api/v1/health", null, null).expect(503);
            assertThat(health.get("status").asString()).isEqualTo("STARTING");
            assertThat(health.get("decisionPort").asString()).isEqualTo("CLOSED");
            assertThat(isOpen(decisions)).isFalse();
            assertThat(health.at("/recovery/state").asString()).isEqualTo("RUNNING");
            assertThat(health.at("/ruleSetVersion").isNull()).isTrue();
            starting.get("/api/v1/rules").expectError(503, "NOT_READY");
            starting.post("/api/v1/rule-sets", "{}").expectError(503, "NOT_READY");
            starting.send("GET", "/api/v1/rules", null, null).expectError(401, "UNAUTHORIZED");
            blocker.rollback();
            try (ConfigurableApplicationContext started = context.get()) {
                assertThat(started.isRunning()).isTrue();
                assertThat(isOpen(decisions)).isTrue();
                assertThat(starting.get("/api/v1/health")
                                .expect(200)
                                .get("status")
                                .asString())
                        .isEqualTo("UP");
                starting.get("/api/v1/rules").expect(200);
            }
        }
    }

    static int freePort() throws IOException {
        try (ServerSocket free = new ServerSocket(0)) {
            return free.getLocalPort();
        }
    }

    @Test
    void doesNotStartWhenItsDecisionPortIsTaken() throws Exception {
        try (ServerSocket other = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            assertThatThrownBy(() -> TestServer.start(database, data, "--prahari.decision-port=" + other.getLocalPort())
                            .close())
                    .hasStackTraceContaining("Failed to bind");
        }
        TestServer.start(database, data).close(); // and it let go of its data directory
    }

    /** A stop must not cut off callers that are already waiting for their answer. */
    @Test
    void aStopLetsRunningDecisionsFinish() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        TestServer server = TestServer.start(database, data, new FaultHooks() {
            @Override
            public void beforeShardOffer(int shardId) {
                arrived.countDown();
                try {
                    goOn.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        server.rule("FIRST", "count(user, 1h) >= 0", "REVIEW", "LIVE");
        server.publish();
        ManagedChannel channel = Grpc.newChannelBuilder(server.target(), InsecureChannelCredentials.create())
                .build();
        var stub = DecisionServiceGrpc.newBlockingStub(channel);
        DecideRequest request = DecideRequest.newBuilder()
                .setRequestId("r1")
                .setCheckpoint(prahari.grpc.v1.Checkpoint.CHECKPOINT_PAYMENT)
                .setUserId("u")
                .setDeviceId("d")
                .setPayeeId("p")
                .setAmountPaise(100)
                .build();
        var answer = CompletableFuture.supplyAsync(() -> stub.decide(request));
        arrived.await();
        var stopped = CompletableFuture.runAsync(server::close);
        // New calls are refused from now on. Each try has another ID, so none waits for the first one.
        Status refused = null;
        for (int i = 0; refused == null && i < 500; i++) {
            Thread.sleep(10);
            try {
                HealthGrpc.newBlockingStub(channel).check(HealthCheckRequest.getDefaultInstance());
            } catch (StatusRuntimeException e) {
                refused = e.getStatus();
            }
        }
        assertThat(refused.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(answer).isNotDone();
        goOn.countDown();
        assertThat(answer.get().getRuleSetVersion()).isEqualTo(2);
        stopped.get();
        channel.shutdownNow();
    }

    /**
     * Whether someone listens there. If nobody does, the operating system may pick this very port for our
     * end of the connection, and then the socket is connected to itself.
     */
    static boolean isOpen(int port) {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            return socket.getLocalPort() != port;
        } catch (IOException e) {
            return false;
        }
    }

    @Test
    void withoutPostgresItGivesUpAfterSomeTries() {
        long from = System.nanoTime();
        assertThatThrownBy(() -> PrahariServer.start(TestServer.arguments(
                        "jdbc:postgresql://127.0.0.1:1/prahari", data, "--spring.flyway.connect-retries=1")))
                .hasStackTraceContaining("Unable to obtain connection from database");
        assertThat(System.nanoTime() - from).as("it waited and tried again").isGreaterThan(1_000_000_000L);
    }

    /** Freezes Postgres, which is worse than stopping it: connections stay open but never answer. */
    @Test
    void decisionsGoOnWhilePostgresHangs() throws Exception {
        String container = TestDatabase.container().getContainerId();
        var docker = DockerClientFactory.instance().client();
        try (TestServer server = TestServer.start(
                database,
                data,
                "--spring.datasource.hikari.connection-timeout=1000",
                "--spring.datasource.hikari.validation-timeout=500",
                "--spring.datasource.hikari.data-source-properties.socketTimeout=2",
                "--spring.datasource.hikari.data-source-properties.connectTimeout=1",
                "--prahari.postgres-check-interval=200ms")) {
            server.rule("BIG", "txn.amount > 100", "REVIEW", "LIVE");
            server.publish();
            docker.pauseContainerCmd(container).exec();
            try {
                server.post("/api/v1/rule-sets", "{}").expectError(503, "DEPENDENCY_UNAVAILABLE");
                server.post("/api/v1/profiles/reload", null).expectError(503, "DEPENDENCY_UNAVAILABLE");
                awaitStatus(server, "DEGRADED");
                var health = server.get("/api/v1/health").expect(200);
                assertThat(health.get("postgres").asString()).isEqualTo("DOWN");
                for (int i = 0; i < 100; i++) {
                    Decision decision = server.pay("r" + i, "U1", "P1", 20_000);
                    assertThat(decision.fallback()).isEqualTo(Fallback.NONE);
                    assertThat(decision.reasons()).containsExactly("BIG");
                    assertThat(decision.ruleSetVersion())
                            .as("the failed publish")
                            .isEqualTo(2);
                }
            } finally {
                docker.unpauseContainerCmd(container).exec();
            }
            awaitStatus(server, "UP");
            assertThat(server.publish().get("version").asLong()).isGreaterThan(2);
        }
    }

    /** FM-SHD-2. The other shards go on, but half of the payments get a fallback, so "UP" would be a lie. */
    @Test
    void aHangingShardShowsInTheHealth() throws Exception {
        CountDownLatch goOn = new CountDownLatch(1);
        AtomicBoolean hang = new AtomicBoolean();
        try (TestServer server = TestServer.start(database, data, new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                if (hang.compareAndSet(true, false)) {
                    try {
                        goOn.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        })) {
            server.rule("ANY", "count(user, 1h) >= 0", "REVIEW", "LIVE");
            server.publish();
            awaitStatus(server, "UP");
            hang.set(true);
            assertThat(server.pay("p", "U1", "P1", 100).fallback()).isNotEqualTo(Fallback.NONE);
            awaitStatus(server, "DEGRADED");
            goOn.countDown();
            awaitStatus(server, "UP");
        }
    }

    private static void awaitStatus(TestServer server, String status) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            if (server.get("/api/v1/health").body().get("status").asString().equals(status)) {
                return;
            }
            Thread.sleep(100);
        }
        assertThat(server.get("/api/v1/health").body().get("status").asString()).isEqualTo(status);
    }
}
