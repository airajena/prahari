package io.github.airajena.prahari.server.decision;

import io.github.airajena.prahari.server.EngineHost;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.protobuf.services.HealthStatusManager;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import prahari.grpc.v1.DecisionServiceGrpc;

/**
 * The gRPC server for decisions. Spring opens and closes it, and has no part in a call (ADR-008).
 *
 * <p>It stays closed until the counters are rebuilt, because until then every answer would be too
 * trusting. Because it needs the {@link EngineHost}, Spring closes it before the engine.
 */
@Component
public class DecisionPort {

    private static final Logger LOG = LoggerFactory.getLogger(DecisionPort.class);

    private static final int MAX_MESSAGE_BYTES = 64 * 1024;

    /** Far longer than any decision takes. */
    private static final long CLOSE_WAIT_SECONDS = 5;

    private final EngineHost host;
    private final MeterRegistry metrics;
    private final InetSocketAddress address;
    private final HealthStatusManager health = new HealthStatusManager();
    private volatile Server server;

    DecisionPort(
            EngineHost host,
            MeterRegistry metrics,
            @Value("${prahari.decision-address}") String address,
            @Value("${prahari.decision-port}") int port) {
        this.host = host;
        this.metrics = metrics;
        this.address = new InetSocketAddress(address, port);
    }

    /** @throws IOException if the port is taken */
    public synchronized void open() throws IOException {
        server = builder(address, new DecisionService(host.engine(), metrics))
                .addService(health.getHealthService())
                .build()
                .start();
        health.setStatus(DecisionServiceGrpc.SERVICE_NAME, ServingStatus.SERVING);
        LOG.info("decision_port_open: {}", server.getListenSockets());
    }

    /** One virtual thread per call: it waits for shards most of the time (ADR-012). */
    static ServerBuilder<?> builder(InetSocketAddress address, DecisionService service) {
        return NettyServerBuilder.forAddress(address)
                .executor(Executors.newThreadPerTaskExecutor(
                        Thread.ofVirtual().name("prahari-request-", 0).factory()))
                .maxInboundMessageSize(MAX_MESSAGE_BYTES)
                .addService(service);
    }

    public boolean isOpen() {
        Server now = server;
        return now != null && !now.isShutdown();
    }

    /** Only when open. */
    public int port() {
        return server.getPort();
    }

    /** Refuses new calls with {@code UNAVAILABLE} and lets running ones finish. */
    @PreDestroy
    synchronized void close() throws InterruptedException {
        if (server == null) {
            return;
        }
        health.enterTerminalState();
        server.shutdown();
        if (!server.awaitTermination(CLOSE_WAIT_SECONDS, TimeUnit.SECONDS)) {
            server.shutdownNow();
        }
    }
}
