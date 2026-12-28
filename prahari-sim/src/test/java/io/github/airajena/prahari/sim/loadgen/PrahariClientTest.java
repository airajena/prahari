package io.github.airajena.prahari.sim.loadgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.sim.loadgen.Answer.Source;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.services.HealthStatusManager;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import prahari.grpc.v1.Action;
import prahari.grpc.v1.DecideRequest;
import prahari.grpc.v1.DecideResponse;
import prahari.grpc.v1.DecisionServiceGrpc;

/** How a caller must behave (05 §2.7), against a server that does whatever the test wants. */
class PrahariClientTest {

    private static final DecideResponse BLOCK = DecideResponse.newBuilder()
            .setAction(Action.ACTION_BLOCK)
            .addReasonCodes("R1")
            .setRuleSetVersion(7)
            .setProfileVersion(3)
            .setServerLatencyMicros(40)
            .build();

    /** What each attempt gets, in order; the last one repeats. An OK answers {@link #answer}. */
    private volatile List<Status> script = List.of(Status.OK);

    private volatile DecideResponse answer = BLOCK;
    private final List<DecideRequest> received = new CopyOnWriteArrayList<>();
    private final HealthStatusManager health = new HealthStatusManager();
    private Server server;
    private PrahariClient client;

    @BeforeEach
    void start() throws IOException {
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name)
                .addService(health.getHealthService())
                .addService(new DecisionServiceGrpc.DecisionServiceImplBase() {
                    @Override
                    public void decide(DecideRequest request, StreamObserver<DecideResponse> caller) {
                        received.add(request);
                        Status status = script.get(Math.min(received.size(), script.size()) - 1);
                        if (status.isOk()) {
                            caller.onNext(answer);
                            caller.onCompleted();
                        } else if (status.getCode() != Status.Code.DEADLINE_EXCEEDED) {
                            caller.onError(status.asException());
                        } // else silence, so the client's own deadline runs out
                    }
                })
                .build()
                .start();
        client = new PrahariClient(List.of(InProcessChannelBuilder.forName(name).build()));
    }

    @AfterEach
    void stop() {
        client.close();
        server.shutdownNow();
    }

    private static DecisionRequest payment(long paise) {
        return new DecisionRequest(
                "r1",
                Checkpoint.PAYMENT,
                "u",
                "d",
                "p",
                paise,
                "P2P",
                true,
                false,
                -1_500_000,
                Map.of("app_version", "4.2.0"));
    }

    @Test
    void sendsEveryFieldAndReadsTheAnswer() {
        Answer got = client.apply(payment(123));

        assertThat(got).isEqualTo(new Answer(DecisionAction.BLOCK, List.of("R1"), Source.RULES, 7, 3));
        DecideRequest sent = received.getFirst();
        assertThat(sent.getRequestId()).isEqualTo("r1");
        assertThat(sent.getCheckpoint()).isEqualTo(prahari.grpc.v1.Checkpoint.CHECKPOINT_PAYMENT);
        assertThat(sent.getUserId()).isEqualTo("u");
        assertThat(sent.getDeviceId()).isEqualTo("d");
        assertThat(sent.getPayeeId()).isEqualTo("p");
        assertThat(sent.getAmountPaise()).isEqualTo(123);
        assertThat(sent.getMerchantCategory()).isEqualTo("P2P");
        assertThat(sent.getDeviceIsNew()).isTrue();
        assertThat(sent.getPayeeIsNew()).isFalse();
        assertThat(sent.getClientTime().getSeconds()).isEqualTo(-2);
        assertThat(sent.getClientTime().getNanos()).isEqualTo(500_000_000);
        assertThat(sent.getMetadataMap()).containsExactly(Map.entry("app_version", "4.2.0"));
        assertThat(client.serverLatency().getMaxValue()).isBetween(39_000L, 41_000L);
    }

    @Test
    void retriesTheIdenticalRequestAndUsesTheFirstAnswer() {
        script = List.of(Status.UNAVAILABLE, Status.DEADLINE_EXCEEDED, Status.OK);
        assertThat(client.apply(payment(100)).action()).isEqualTo(DecisionAction.BLOCK);
        assertThat(received).hasSize(3);
        assertThat(received).containsOnly(received.getFirst());
    }

    @ParameterizedTest
    @EnumSource(
            value = Status.Code.class,
            names = {"UNAVAILABLE", "DEADLINE_EXCEEDED"})
    void decidesItselfAfterThreeAttempts(Status.Code code) {
        script = List.of(code.toStatus());
        long from = System.nanoTime();
        Answer small = client.apply(payment(200_000));
        assertThat(System.nanoTime() - from).isLessThan(Duration.ofSeconds(2).toNanos());

        assertThat(received).hasSize(3);
        assertThat(small.action()).isEqualTo(DecisionAction.ALLOW);
        assertThat(small.source()).isEqualTo(Source.CLIENT_FALLBACK);
        assertThat(client.apply(payment(200_001)).action()).isEqualTo(DecisionAction.REVIEW);
    }

    /** Otherwise an overloaded server would get three times the load and never recover. */
    @Test
    void stopsRetryingWhileMostCallsFail() {
        script = List.of(Status.UNAVAILABLE);
        for (int i = 0; i < 30; i++) {
            client.apply(payment(100));
        }
        received.clear();
        for (int i = 0; i < 10; i++) {
            assertThat(client.apply(payment(100)).source()).isEqualTo(Source.CLIENT_FALLBACK);
        }
        assertThat(received).as("one attempt each").hasSize(10);

        script = List.of(Status.OK);
        for (int i = 0; i < 600; i++) {
            client.apply(payment(100));
        }
        received.clear();
        script = List.of(Status.UNAVAILABLE, Status.OK);
        assertThat(client.apply(payment(100)).source()).isEqualTo(Source.RULES);
        assertThat(received).as("retries are back").hasSize(2);
    }

    @Test
    void doesNotRetryAfterABugInPrahari() {
        script = List.of(Status.INTERNAL);
        assertThat(client.apply(payment(100)).source()).isEqualTo(Source.CLIENT_FALLBACK);
        assertThat(received).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(
            value = Status.Code.class,
            names = {"INVALID_ARGUMENT", "ALREADY_EXISTS"})
    void showsItsOwnBugsInsteadOfHidingThem(Status.Code code) {
        script = List.of(code.toStatus());
        assertThatThrownBy(() -> client.apply(payment(100))).isInstanceOf(StatusRuntimeException.class);
        assertThat(received).hasSize(1);
    }

    @Test
    void neverRetriesAFallback() {
        answer = DecideResponse.newBuilder()
                .setAction(Action.ACTION_ALLOW)
                .setFallback(true)
                .build();
        assertThat(client.apply(payment(100)).source()).isEqualTo(Source.FALLBACK);
        assertThat(received).hasSize(1);
    }

    @Test
    void anActionItDoesNotKnowMeansReview() {
        answer = DecideResponse.newBuilder().setActionValue(99).build();
        assertThat(client.apply(payment(100)).action()).isEqualTo(DecisionAction.REVIEW);
    }

    @Test
    void findsOutBeforeARunWhetherAnybodyIsThere() throws Exception {
        assertThatThrownBy(() -> client.requireServing(Duration.ofSeconds(5)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("no Prahari takes decisions");
        health.setStatus(DecisionServiceGrpc.SERVICE_NAME, ServingStatus.NOT_SERVING);
        assertThatThrownBy(() -> client.requireServing(Duration.ofSeconds(5))).hasMessageContaining("NOT_SERVING");
        health.setStatus(DecisionServiceGrpc.SERVICE_NAME, ServingStatus.SERVING);
        client.requireServing(Duration.ofSeconds(5));

        try (PrahariClient nobody = new PrahariClient("127.0.0.1:1")) {
            assertThatThrownBy(() -> nobody.requireServing(Duration.ofMillis(300)))
                    .isInstanceOf(IOException.class);
            assertThat(nobody.apply(payment(100)).source()).isEqualTo(Source.CLIENT_FALLBACK);
        }
    }
}
