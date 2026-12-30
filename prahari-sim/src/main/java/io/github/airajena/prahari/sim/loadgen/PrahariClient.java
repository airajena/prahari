package io.github.airajena.prahari.sim.loadgen;

import com.google.protobuf.Timestamp;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.sim.loadgen.Answer.Source;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.stream.Stream;
import org.HdrHistogram.ConcurrentHistogram;
import org.HdrHistogram.Histogram;
import prahari.grpc.v1.Action;
import prahari.grpc.v1.Checkpoint;
import prahari.grpc.v1.DecideRequest;
import prahari.grpc.v1.DecideResponse;
import prahari.grpc.v1.DecisionServiceGrpc;

/**
 * Asks a running Prahari over gRPC, the way a payment service should (05 §2.7): a few connections that
 * stay open, a deadline on each call, two retries with the same request ID, no retries while most calls fail, and
 * its own fallback if nothing helps.
 *
 * <p>A call blocks its thread, so use one virtual thread per request.
 */
public final class PrahariClient implements Function<DecisionRequest, Answer>, AutoCloseable {

    /** The server's own time limit of 20 ms plus time for the network. */
    static final Duration DEADLINE = Duration.ofMillis(50);

    /**
     * gRPC serves a connection with one network thread at each end. At 5,000 calls a second a single one
     * was busy for 62% of the time, so after a short pause it could not catch up (09 §7.3).
     */
    private static final int CONNECTIONS = 4;

    /** Average waits before the second and the third attempt. */
    private static final long[] BACKOFF_NANOS = {5_000_000, 10_000_000};

    private static final long WARM_UP_NANOS = TimeUnit.SECONDS.toNanos(4);
    private static final Duration SETTLE = Duration.ofSeconds(2);
    private static final int WARM_UP_CALLERS = 32;
    private static final long FALLBACK_LIMIT_PAISE = 200_000;
    private static final long RECONNECT_EVERY_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final List<ManagedChannel> channels;
    private final List<DecisionServiceGrpc.DecisionServiceBlockingStub> decisions;
    private final AtomicInteger calls = new AtomicInteger();
    private final RetryBudget retries = new RetryBudget();
    private final Histogram serverLatency = new ConcurrentHistogram(3);
    private final AtomicLong lastReconnect = new AtomicLong(System.nanoTime());

    /** @param target for example {@code localhost:9090} */
    public PrahariClient(String target) {
        this(Stream.generate(() -> Grpc.newChannelBuilder(target, InsecureChannelCredentials.create())
                        .build())
                .limit(CONNECTIONS)
                .toList());
    }

    PrahariClient(List<ManagedChannel> channels) {
        this.channels = channels;
        this.decisions =
                channels.stream().map(DecisionServiceGrpc::newBlockingStub).toList();
    }

    /**
     * Opens every connection.
     *
     * @throws IOException if no Prahari takes decisions there
     */
    public void requireServing(Duration atMost) throws IOException {
        for (ManagedChannel channel : channels) {
            requireServing(channel, atMost);
        }
    }

    private static void requireServing(ManagedChannel channel, Duration atMost) throws IOException {
        ServingStatus status;
        try {
            status = HealthGrpc.newBlockingStub(channel)
                    .withWaitForReady()
                    .withDeadlineAfter(atMost)
                    .check(HealthCheckRequest.newBuilder()
                            .setService(DecisionServiceGrpc.SERVICE_NAME)
                            .build())
                    .getStatus();
        } catch (StatusRuntimeException e) {
            throw new IOException("no Prahari takes decisions at " + channel.authority() + ": " + e.getStatus(), e);
        }
        if (status != ServingStatus.SERVING) {
            throw new IOException("Prahari at " + channel.authority() + " is " + status);
        }
    }

    /**
     * Makes some thousand calls to a server in this process that answers everything. On a cold JVM the
     * first calls take longer than their deadline, and a run that starts like that measures only its own
     * sender. The real Prahari must not get these calls, because it counts every request.
     */
    public static void warmUp() throws IOException, InterruptedException {
        Server server = NettyServerBuilder.forAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
                .directExecutor()
                .addService(new DecisionServiceGrpc.DecisionServiceImplBase() {
                    @Override
                    public void decide(DecideRequest request, StreamObserver<DecideResponse> caller) {
                        caller.onNext(DecideResponse.newBuilder()
                                .setDecisionId(request.getRequestId())
                                .setAction(Action.ACTION_ALLOW)
                                .addReasonCodes("WARM_UP")
                                .build());
                        caller.onCompleted();
                    }
                })
                .build()
                .start();
        AtomicInteger next = new AtomicInteger();
        long end = System.nanoTime() + WARM_UP_NANOS;
        try (PrahariClient client = new PrahariClient("127.0.0.1:" + server.getPort());
                ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < WARM_UP_CALLERS; i++) {
                callers.execute(() -> {
                    while (System.nanoTime() < end) {
                        client.apply(new DecisionRequest(
                                "warm-up-" + next.getAndIncrement(),
                                io.github.airajena.prahari.core.Checkpoint.PAYMENT,
                                "u",
                                "d",
                                "p",
                                100,
                                "P2P",
                                false,
                                false));
                    }
                });
            }
        } finally {
            server.shutdownNow();
        }
        // The JVM is still busy compiling what it has seen, and would take the processor from Prahari.
        Thread.sleep(SETTLE);
    }

    /**
     * Never fails because Prahari is slow or away.
     *
     * @throws StatusRuntimeException if Prahari refuses the request, which is a bug of the caller
     */
    @Override
    public Answer apply(DecisionRequest request) {
        DecideRequest message = toMessage(request);
        var connection = decisions.get(Math.floorMod(calls.getAndIncrement(), decisions.size()));
        for (int attempt = 0; ; attempt++) {
            try {
                DecideResponse response = connection.withDeadlineAfter(DEADLINE).decide(message);
                retries.answered();
                serverLatency.recordValue(response.getServerLatencyMicros() * 1_000);
                return toAnswer(response);
            } catch (StatusRuntimeException e) {
                Status.Code code = e.getStatus().getCode();
                boolean mayRetry = code == Status.Code.UNAVAILABLE || code == Status.Code.DEADLINE_EXCEEDED;
                if (!mayRetry && code != Status.Code.INTERNAL) {
                    throw e;
                }
                if (code == Status.Code.UNAVAILABLE) {
                    reconnectSoon();
                }
                if (!mayRetry || !retries.failed() || attempt == BACKOFF_NANOS.length) {
                    return ownFallback(request);
                }
                // Half to one and a half times the average, so that callers do not retry in step.
                long average = BACKOFF_NANOS[attempt];
                LockSupport.parkNanos(average / 2 + ThreadLocalRandom.current().nextLong(average));
            }
        }
    }

    /** gRPC waits longer and longer between tries to connect, up to minutes. A payment service cannot. */
    private void reconnectSoon() {
        long last = lastReconnect.get();
        long now = System.nanoTime();
        if (now - last > RECONNECT_EVERY_NANOS && lastReconnect.compareAndSet(last, now)) {
            channels.forEach(ManagedChannel::resetConnectBackoff);
        }
    }

    /** The same rule as Prahari's fallback (FR-8). */
    private static Answer ownFallback(DecisionRequest request) {
        return new Answer(
                request.amountPaise() <= FALLBACK_LIMIT_PAISE ? DecisionAction.ALLOW : DecisionAction.REVIEW,
                List.of(Source.CLIENT_FALLBACK.name()),
                Source.CLIENT_FALLBACK,
                0,
                0);
    }

    private static DecideRequest toMessage(DecisionRequest request) {
        DecideRequest.Builder message = DecideRequest.newBuilder()
                .setRequestId(request.requestId())
                .setCheckpoint(
                        switch (request.checkpoint()) {
                            case PAYMENT -> Checkpoint.CHECKPOINT_PAYMENT;
                            case ADD_PAYEE -> Checkpoint.CHECKPOINT_ADD_PAYEE;
                        })
                .setUserId(request.userId())
                .setDeviceId(request.deviceId())
                .setPayeeId(request.payeeId())
                .setAmountPaise(request.amountPaise())
                .setMerchantCategory(request.merchantCategory())
                .setDeviceIsNew(request.deviceIsNew())
                .setPayeeIsNew(request.payeeIsNew())
                .putAllMetadata(request.metadata());
        if (request.clientTimeMicros() != 0) {
            message.setClientTime(Timestamp.newBuilder()
                    .setSeconds(Math.floorDiv(request.clientTimeMicros(), 1_000_000L))
                    .setNanos((int) Math.floorMod(request.clientTimeMicros(), 1_000_000L) * 1_000));
        }
        return message.build();
    }

    private static Answer toAnswer(DecideResponse response) {
        DecisionAction action = switch (response.getAction()) {
            case ACTION_ALLOW -> DecisionAction.ALLOW;
            case ACTION_CHALLENGE -> DecisionAction.CHALLENGE;
            case ACTION_BLOCK -> DecisionAction.BLOCK;
            // An action from a newer Prahari counts as the safe one in the middle (05 §6.1).
            case ACTION_REVIEW, ACTION_UNSPECIFIED, UNRECOGNIZED -> DecisionAction.REVIEW;
        };
        return new Answer(
                action,
                List.copyOf(response.getReasonCodesList()),
                response.getFallback() ? Source.FALLBACK : Source.RULES,
                response.getRuleSetVersion(),
                response.getProfileVersion());
    }

    /** Nanoseconds each answered call spent inside Prahari, as Prahari says. */
    public Histogram serverLatency() {
        return serverLatency;
    }

    @Override
    public void close() {
        channels.forEach(ManagedChannel::shutdownNow);
    }
}
