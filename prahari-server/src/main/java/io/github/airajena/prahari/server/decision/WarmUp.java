package io.github.airajena.prahari.server.decision;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.MonotonicClock;
import io.github.airajena.prahari.core.decision.Sequencer;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import prahari.grpc.v1.Checkpoint;
import prahari.grpc.v1.DecideRequest;
import prahari.grpc.v1.DecisionServiceGrpc;

/**
 * Makes some thousand calls before the decision port opens. Java first runs new code slowly and compiles
 * it once it is used a lot, so without this the first callers would run into the time limit.
 *
 * <p>The calls take the same way as real ones, network included, but to an engine that is thrown away
 * afterwards. So they reach neither the real counters nor the journal.
 */
@Component
public class WarmUp {

    private static final Logger LOG = LoggerFactory.getLogger(WarmUp.class);

    private static final int CALLERS = 16;
    private static final long MAX_NANOS = TimeUnit.SECONDS.toNanos(10);

    private final int requests;

    WarmUp(@Value("${prahari.warm-up-requests}") int requests) {
        this.requests = requests;
    }

    /** @param real the engine whose rules and profiles to use */
    public void run(DecisionEngine real) throws IOException, InterruptedException {
        if (requests == 0) {
            return;
        }
        long from = System.nanoTime();
        List<String> users =
                real.profiles().users().keySet().stream().limit(1_000).toList();
        List<String> payees =
                real.profiles().payees().keySet().stream().limit(1_000).toList();
        DecisionEngine engine = new DecisionEngine(
                EngineConfig.defaults(),
                real.ruleSet(),
                real.profiles(),
                new Sequencer(new MonotonicClock(0), 0),
                FaultHooks.NONE);
        engine.start();
        Thread journal = Thread.ofVirtual().start(() -> throwAwayRecords(engine));
        // Of the same type as the real one, so that the compiled code fits.
        var metrics = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        Server server = DecisionPort.builder(
                        new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                        new DecisionService(engine, metrics))
                .build()
                .start();
        ManagedChannel channel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort())
                .usePlaintext()
                .build();
        AtomicInteger next = new AtomicInteger();
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < CALLERS; i++) {
                callers.execute(() -> {
                    var stub = DecisionServiceGrpc.newBlockingStub(channel);
                    int n;
                    while ((n = next.getAndIncrement()) < requests && System.nanoTime() - from < MAX_NANOS) {
                        try {
                            var _ = stub.decide(request(n, users, payees));
                        } catch (StatusRuntimeException e) {
                            LOG.warn("warm_up_call_failed: {}", e.getStatus());
                            return;
                        }
                    }
                });
            }
        } finally {
            channel.shutdownNow();
            server.shutdownNow().awaitTermination();
            engine.close();
            journal.interrupt();
        }
        LOG.info(
                "warm_up_done: {} calls in {} ms",
                Math.min(next.get(), requests),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - from));
    }

    private static void throwAwayRecords(DecisionEngine engine) {
        while (!Thread.currentThread().isInterrupted()) {
            if (engine.journal().poll() == null) {
                engine.journal().awaitRecord(1_000_000);
            }
        }
    }

    private static DecideRequest request(int n, List<String> users, List<String> payees) {
        String user = users.isEmpty() ? "U" + n % 1_000 : users.get(n % users.size());
        DecideRequest.Builder request = DecideRequest.newBuilder()
                .setRequestId("warm-up-" + n)
                .setUserId(user)
                .setDeviceId("D-" + user)
                .setPayeeId(payees.isEmpty() ? "P" + n % 777 : payees.get(n * 7 % payees.size()))
                .setDeviceIsNew(n % 10 == 0)
                .setPayeeIsNew(n % 4 == 0);
        return n % 8 == 0
                ? request.setCheckpoint(Checkpoint.CHECKPOINT_ADD_PAYEE).build()
                : request.setCheckpoint(Checkpoint.CHECKPOINT_PAYMENT)
                        .setAmountPaise(100L * (1 + n % 30_000))
                        .setMerchantCategory("P2P")
                        .build();
    }
}
