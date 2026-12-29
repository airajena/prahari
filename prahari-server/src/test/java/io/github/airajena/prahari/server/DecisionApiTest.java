package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.google.protobuf.Timestamp;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.DecisionStats;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import io.grpc.health.v1.HealthGrpc;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import prahari.grpc.v1.Action;
import prahari.grpc.v1.Checkpoint;
import prahari.grpc.v1.DecideRequest;
import prahari.grpc.v1.DecideResponse;
import prahari.grpc.v1.DecisionServiceGrpc;
import prahari.grpc.v1.DecisionServiceGrpc.DecisionServiceBlockingStub;
import prahari.grpc.v1.FallbackReason;

/** The decision API through a real connection (05 §2, FR-1 to FR-4, FR-11, FR-12). */
@Timeout(30) // without the time limit, some calls here would wait for ever
class DecisionApiTest {

    @TempDir
    static Path data;

    /** While set, every shard waits for it before it answers. */
    private static volatile CountDownLatch stalled;

    private static volatile boolean broken;

    private static TestServer server;
    private static ManagedChannel channel;
    private static DecisionServiceBlockingStub prahari;
    private static long profiles;

    @BeforeAll
    static void start() {
        TestDatabase database = new TestDatabase();
        TestServer.start(database, data).close(); // creates the tables
        profiles = database.addProfiles(10, 5, 10_000);
        server = TestServer.start(database, data, new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                CountDownLatch latch = stalled;
                if (latch != null) {
                    try {
                        latch.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            @Override
            public void beforeShardOffer(int shardId) {
                if (broken) {
                    throw new IllegalStateException("secret detail");
                }
            }
        });
        server.rule("BIG", "txn.amount > 1000", "REVIEW", "LIVE");
        server.rule("HUGE", "txn.amount > 50000 && device.is_new", "BLOCK", "LIVE");
        server.rule("SHOP", "txn.merchant_category == \"SHOP\" && payee.is_new", "CHALLENGE", "LIVE");
        server.rule("THIRD", "count(user, 1h) >= 2", "CHALLENGE", "LIVE");
        server.rule("QUIET", "txn.amount > 0", "BLOCK", "SHADOW");
        String spree = TestServer.ruleJson("SPREE", "count(user, 1h) >= 100", "CHALLENGE")
                .replace("\"PAYMENT\"", "\"ADD_PAYEE\"");
        server.post("/api/v1/rules", spree).expect(201);
        server.mode("SPREE", "SHADOW").expect(200);
        server.publish(); // 2
        channel = Grpc.newChannelBuilder(server.target(), InsecureChannelCredentials.create())
                .build();
        prahari = DecisionServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void heal() {
        broken = false;
        if (stalled != null) {
            stalled.countDown();
            stalled = null;
        }
    }

    @AfterAll
    static void stop() {
        channel.shutdownNow();
        server.close();
    }

    private static DecideRequest.Builder payment(String id, String user, long rupees) {
        return DecideRequest.newBuilder()
                .setRequestId(id)
                .setCheckpoint(Checkpoint.CHECKPOINT_PAYMENT)
                .setUserId(user)
                .setDeviceId("D-" + user)
                .setPayeeId("P-" + user)
                .setAmountPaise(rupees * 100);
    }

    private static Status refused(DecideRequest request) {
        return catchThrowableOfType(StatusRuntimeException.class, () -> prahari.decide(request))
                .getStatus();
    }

    @Test
    void anAnswerSaysWhatToDoAndWhy() {
        DecideResponse answer =
                prahari.decide(payment("a1", "a", 60_000).setDeviceIsNew(true).build());

        assertThat(answer.getAction()).isEqualTo(Action.ACTION_BLOCK);
        assertThat(answer.getReasonCodesList())
                .as("strictest first, and no shadow rule")
                .containsExactly("HUGE", "BIG");
        assertThat(answer.getDecisionId()).matches("d-\\d{16}");
        assertThat(answer.getRuleSetVersion()).isEqualTo(2);
        assertThat(answer.getProfileVersion()).isEqualTo(profiles);
        assertThat(answer.getFallback()).isFalse();
        assertThat(answer.getFallbackReason()).isEqualTo(FallbackReason.FALLBACK_REASON_UNSPECIFIED);
        assertThat(answer.getIdempotentReplay()).isFalse();
        assertThat(answer.getServerLatencyMicros()).isPositive();
    }

    @Test
    void theOtherActionsAndFieldsArrive() {
        DecideResponse allowed = prahari.decide(payment("b1", "b", 1).build());
        assertThat(allowed.getAction()).isEqualTo(Action.ACTION_ALLOW);
        assertThat(allowed.getReasonCodesList()).isEmpty();
        assertThat(prahari.decide(payment("b2", "b", 2_000).build()).getAction())
                .isEqualTo(Action.ACTION_REVIEW);
        DecideResponse shop = prahari.decide(payment("b3", "b-other", 5)
                .setMerchantCategory("SHOP")
                .setPayeeIsNew(true)
                .build());
        assertThat(shop.getAction()).isEqualTo(Action.ACTION_CHALLENGE);
        assertThat(shop.getReasonCodesList()).containsExactly("SHOP");
        assertThat(prahari.decide(addPayee("b4").build()).getAction()).isEqualTo(Action.ACTION_ALLOW);
    }

    private static DecideRequest.Builder addPayee(String id) {
        return payment(id, "adder", 0).setCheckpoint(Checkpoint.CHECKPOINT_ADD_PAYEE);
    }

    static Stream<Arguments> badRequests() {
        String id = "request_id: must have 1 to 64 characters";
        String characters = ": may only contain A-Z a-z 0-9 . _ : -";
        return Stream.of(
                bad(r -> r.clearRequestId(), id),
                bad(r -> r.setRequestId("x".repeat(65)), id),
                bad(r -> r.setRequestId("a b"), "request_id" + characters),
                bad(r -> r.setRequestId("a\nb"), "request_id" + characters),
                bad(r -> r.clearCheckpoint(), "checkpoint: must be CHECKPOINT_PAYMENT or CHECKPOINT_ADD_PAYEE"),
                bad(r -> r.setCheckpointValue(9), "checkpoint: must be CHECKPOINT_PAYMENT or CHECKPOINT_ADD_PAYEE"),
                bad(r -> r.clearUserId(), "user_id: must have 1 to 64 characters"),
                bad(r -> r.setDeviceId("é"), "device_id" + characters),
                bad(r -> r.setPayeeId("a/b"), "payee_id" + characters),
                bad(r -> r.setAmountPaise(0), "amount_paise: must be 1 to 1000000000000 for CHECKPOINT_PAYMENT"),
                bad(r -> r.setAmountPaise(-1), "amount_paise: must be 1 to 1000000000000 for CHECKPOINT_PAYMENT"),
                bad(
                        r -> r.setAmountPaise(1_000_000_000_001L),
                        "amount_paise: must be 1 to 1000000000000 for CHECKPOINT_PAYMENT"),
                bad(
                        r -> r.setCheckpoint(Checkpoint.CHECKPOINT_ADD_PAYEE),
                        "amount_paise: must be 0 for CHECKPOINT_ADD_PAYEE"),
                bad(
                        r -> r.setCheckpoint(Checkpoint.CHECKPOINT_ADD_PAYEE)
                                .setAmountPaise(0)
                                .setMerchantCategory("P2P"),
                        "merchant_category: must be empty for CHECKPOINT_ADD_PAYEE"),
                bad(r -> r.setMerchantCategory("x".repeat(33)), "merchant_category: must have at most 32 characters"),
                bad(r -> r.setMerchantCategory("P-2"), "merchant_category: may only contain A-Z a-z 0-9 _"),
                bad(
                        r -> r.setClientTime(Timestamp.newBuilder().setSeconds(Long.MAX_VALUE)),
                        "client_time: is not a valid time"),
                bad(r -> r.setClientTime(Timestamp.newBuilder().setNanos(-1)), "client_time: is not a valid time"),
                bad(r -> r.putMetadata("", "v"), "metadata: every key must have 1 to 64 characters"),
                bad(r -> r.putMetadata("k".repeat(65), "v"), "metadata: every key must have 1 to 64 characters"),
                bad(r -> r.putMetadata("k", "v".repeat(257)), "metadata: every value must have at most 256 characters"),
                bad(
                        r -> {
                            for (int i = 0; i < 17; i++) {
                                r.putMetadata("k" + i, "v");
                            }
                            return r;
                        },
                        "metadata: must have at most 16 entries"));
    }

    private static Arguments bad(UnaryOperator<DecideRequest.Builder> mistake, String message) {
        return Arguments.of(mistake, message);
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("badRequests")
    void aBadFieldIsNamed(UnaryOperator<DecideRequest.Builder> mistake, String message) {
        Status status = refused(mistake.apply(payment("bad", "bad", 1)).build());
        assertThat(status.getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(status.getDescription()).isEqualTo(message);
    }

    @Test
    void refusedRequestsAreNeitherRememberedNorCounted() {
        for (int i = 0; i < 3; i++) {
            assertThat(refused(payment("c1", "c", 0).build()).getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        }
        DecideResponse fixed = prahari.decide(payment("c1", "c", 1).build());
        assertThat(fixed.getIdempotentReplay()).isFalse();
        assertThat(fixed.getReasonCodesList()).as("not the third").isEmpty();
    }

    @Test
    void everyLimitItselfIsAllowed() {
        String longest = "aZ09._:-".repeat(8);
        DecideRequest.Builder request = payment(longest, longest, 1)
                .setDeviceId(longest)
                .setPayeeId(longest)
                .setAmountPaise(1_000_000_000_000L)
                .setMerchantCategory("aZ09_678".repeat(4))
                .setClientTime(
                        Timestamp.newBuilder().setSeconds(253_402_300_799L).setNanos(999_999_999));
        for (int i = 0; i < 16; i++) {
            request.putMetadata("k".repeat(62) + (10 + i), "₹".repeat(256));
        }
        assertThat(prahari.decide(request.build()).getAction()).isEqualTo(Action.ACTION_REVIEW);
    }

    @Test
    void aRetryGetsTheSameAnswerAndIsNotCounted() {
        DecideRequest request = payment("d1", "d", 2_000).build();
        DecideResponse first = prahari.decide(request);
        // Client time and metadata may differ in a retry.
        DecideResponse again = prahari.decide(request.toBuilder()
                .setClientTime(Timestamp.newBuilder().setSeconds(1))
                .putMetadata("attempt", "2")
                .build());

        assertThat(again.getIdempotentReplay()).isTrue();
        assertThat(again.toBuilder()
                        .setIdempotentReplay(false)
                        .setServerLatencyMicros(first.getServerLatencyMicros())
                        .build())
                .isEqualTo(first);
        assertThat(prahari.decide(payment("d2", "d", 1).build()).getReasonCodesList())
                .as("this is the second payment, not the third")
                .isEmpty();
        assertThat(prahari.decide(payment("d3", "d", 1).build()).getReasonCodesList())
                .containsExactly("THIRD");
    }

    @Test
    void anIdUsedForSomethingElseIsRefused() {
        DecideRequest request = payment("e1", "e", 1).build();
        prahari.decide(request);
        List<DecideRequest> others = List.of(
                request.toBuilder().setAmountPaise(101).build(),
                request.toBuilder().setUserId("other").build(),
                request.toBuilder().setDeviceId("other").build(),
                request.toBuilder().setPayeeId("other").build(),
                request.toBuilder().setMerchantCategory("P2P").build(),
                request.toBuilder().setDeviceIsNew(true).build(),
                request.toBuilder().setPayeeIsNew(true).build(),
                request.toBuilder()
                        .setCheckpoint(Checkpoint.CHECKPOINT_ADD_PAYEE)
                        .setAmountPaise(0)
                        .build());
        for (DecideRequest other : others) {
            Status status = refused(other);
            assertThat(status.getCode()).isEqualTo(Status.Code.ALREADY_EXISTS);
            assertThat(status.getDescription())
                    .isEqualTo("request_id 'e1' was already used in the last 10 minutes"
                            + " with different request fields");
        }
        assertThat(prahari.decide(payment("e2", "e", 1).build()).getReasonCodesList())
                .as("nothing was counted")
                .isEmpty();
    }

    @Test
    void copiesThatArriveTogetherGetOneDecision() throws Exception {
        long before = repeats();
        List<Future<DecideResponse>> answers = new ArrayList<>();
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 100; i++) {
                DecideRequest request = payment("f" + i, "f" + i, 1).build();
                Callable<DecideResponse> call = () -> prahari.decide(request);
                answers.add(callers.submit(call));
                answers.add(callers.submit(call));
            }
        }
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < 200; i += 2) {
            assertThat(answers.get(i).get().getDecisionId())
                    .isEqualTo(answers.get(i + 1).get().getDecisionId());
            ids.add(answers.get(i).get().getDecisionId());
        }
        assertThat(ids).hasSize(100);
        assertThat(repeats() - before).isEqualTo(100);
    }

    private static long repeats() {
        DecisionStats stats = server.engine().stats();
        return stats.repeatsAnswered() + stats.repeatsWaiting();
    }

    @Test
    void aStuckEngineGivesAFallbackAndRemembersIt() {
        stalled = new CountDownLatch(1);
        DecideResponse small = prahari.decide(payment("g1", "g", 2_000).build());
        DecideResponse big = prahari.decide(payment("g2", "g", 2_001).build());
        DecideResponse payee = prahari.decide(addPayee("g3").build());
        stalled.countDown();
        stalled = null;

        assertThat(small.getAction()).isEqualTo(Action.ACTION_ALLOW);
        assertThat(big.getAction()).isEqualTo(Action.ACTION_REVIEW);
        assertThat(payee.getAction()).isEqualTo(Action.ACTION_ALLOW);
        for (DecideResponse answer : List.of(small, big, payee)) {
            assertThat(answer.getFallback()).isTrue();
            assertThat(answer.getFallbackReason()).isEqualTo(FallbackReason.FALLBACK_REASON_TIMEOUT);
            assertThat(answer.getReasonCodesList()).containsExactly("FALLBACK_TIMEOUT");
            assertThat(answer.getServerLatencyMicros())
                    .as("90% of the time limit of 200 ms")
                    .isGreaterThanOrEqualTo(180_000);
        }
        DecideResponse again = prahari.decide(payment("g2", "g", 2_001).build());
        assertThat(again.getFallback()).isTrue();
        assertThat(again.getDecisionId()).isEqualTo(big.getDecisionId());
    }

    /** FM-REQ-5: the payment was attempted, whether or not the caller waited for the answer. */
    @Test
    void aCallerThatGivesUpFindsItsAnswerLater() throws Exception {
        stalled = new CountDownLatch(1);
        DecideRequest request = payment("h1", "h", 1).build();
        StatusRuntimeException gaveUp = catchThrowableOfType(
                StatusRuntimeException.class,
                () -> prahari.withDeadlineAfter(100, TimeUnit.MILLISECONDS).decide(request));
        assertThat(gaveUp.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
        stalled.countDown();
        stalled = null;

        assertThat(prahari.decide(request).getIdempotentReplay()).isTrue();
        prahari.decide(payment("h2", "h", 1).build());
        assertThat(prahari.decide(payment("h3", "h", 1).build()).getReasonCodesList())
                .as("the first one counts, once")
                .containsExactly("THIRD");
    }

    @Test
    void aBugInPrahariIsAnInternalErrorWithoutDetails() {
        broken = true;
        Status status = refused(payment("i1", "i", 1).build());
        assertThat(status.getCode()).isEqualTo(Status.Code.INTERNAL);
        assertThat(status.getDescription()).doesNotContain("secret detail");
        broken = false;
        assertThat(prahari.decide(payment("i2", "i", 1).build()).getFallback()).isFalse();
    }

    @Test
    void messagesOver64KilobytesAreRefusedUnread() {
        Status status = refused(
                payment("j1", "j", 1).putMetadata("k", "v".repeat(64 * 1024)).build());
        assertThat(status.getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    }

    @Test
    void theStandardHealthServiceAnswers() {
        for (String service : List.of("", DecisionServiceGrpc.SERVICE_NAME)) {
            assertThat(HealthGrpc.newBlockingStub(channel)
                            .check(HealthCheckRequest.newBuilder()
                                    .setService(service)
                                    .build())
                            .getStatus())
                    .isEqualTo(ServingStatus.SERVING);
        }
        assertThat(server.get("/api/v1/health").expect(200).get("decisionPort").asString())
                .isEqualTo("OPEN");
    }

    @Test
    void theJournalKeepsWhatTheCallerSent() throws Exception {
        prahari.decide(payment("k1", "k", 7)
                .setDeviceIsNew(true)
                .setMerchantCategory("P2P")
                .setClientTime(Timestamp.newBuilder().setSeconds(1_800_000_000L).setNanos(123_456_789))
                .putMetadata("app_version", "4.2.0")
                .build());
        List<JournaledDecision> found = new ArrayList<>();
        for (int i = 0; i < 100 && found.isEmpty(); i++) {
            Thread.sleep(20); // the journal is written in the background
            new JournalReader(data.resolve("journal")).read((JournaledDecision d) -> {
                if (d.request().requestId().equals("k1")) {
                    found.add(d);
                }
            });
        }
        var request = found.getFirst().request();
        assertThat(request.userId()).isEqualTo("k");
        assertThat(request.deviceId()).isEqualTo("D-k");
        assertThat(request.payeeId()).isEqualTo("P-k");
        assertThat(request.amountPaise()).isEqualTo(700);
        assertThat(request.merchantCategory()).isEqualTo("P2P");
        assertThat(request.deviceIsNew()).isTrue();
        assertThat(request.payeeIsNew()).isFalse();
        assertThat(request.clientTimeMicros()).isEqualTo(1_800_000_000_123_456L);
        assertThat(request.metadata()).containsEntry("app_version", "4.2.0").hasSize(1);
    }
}
