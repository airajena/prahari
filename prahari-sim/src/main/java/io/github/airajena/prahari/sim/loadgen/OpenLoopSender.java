package io.github.airajena.prahari.sim.loadgen;

import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import org.HdrHistogram.ConcurrentHistogram;
import org.HdrHistogram.Histogram;

/**
 * Sends every request at its planned time, whether or not earlier ones have been answered (10 §9.4).
 *
 * <p>Latency counts from the <i>planned</i> time. If the engine stalls, the requests due during the stall
 * all get their real waiting time, instead of being sent later and looking fast (09 §1.1).
 */
public final class OpenLoopSender implements Sender {

    /** Above this at p99.9, the sender itself was too slow and the run says nothing (09 D-2). */
    public static final long MAX_LAG_NANOS = 1_000_000;

    /** Sleeping is only this exact, so the last bit before a request is due is spent spinning. */
    private static final long SPIN_NANOS = 3_000_000;

    private final Function<DecisionRequest, Decision> engine;
    private final ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor();
    private final Histogram latency = new ConcurrentHistogram(3);
    private final Histogram lag = new Histogram(3);
    private long startNanos;
    private boolean started;

    /** @param engine answers one request; called on many threads at once */
    public OpenLoopSender(Function<DecisionRequest, Decision> engine) {
        this.engine = engine;
    }

    @Override
    public CompletableFuture<Decision> send(long offsetMicros, DecisionRequest request) {
        if (!started) {
            started = true;
            startNanos = System.nanoTime() - offsetMicros * 1_000;
        }
        long planned = startNanos + offsetMicros * 1_000;
        long early;
        while ((early = planned - System.nanoTime()) > 0) {
            if (early > SPIN_NANOS) {
                LockSupport.parkNanos(early - SPIN_NANOS);
            } else {
                Thread.onSpinWait();
            }
        }
        lag.recordValue(-early);
        return CompletableFuture.supplyAsync(
                () -> {
                    try {
                        return engine.apply(request);
                    } finally {
                        latency.recordValue(System.nanoTime() - planned);
                    }
                },
                calls);
    }

    @Override
    public void close() {
        calls.close();
    }

    /** Nanoseconds from planned time to answer. Complete after {@link #close}. */
    public Histogram latency() {
        return latency;
    }

    /** Nanoseconds from planned time to when the request was really sent. */
    public Histogram lag() {
        return lag;
    }
}
