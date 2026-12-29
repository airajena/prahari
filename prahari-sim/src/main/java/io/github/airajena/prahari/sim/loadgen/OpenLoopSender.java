package io.github.airajena.prahari.sim.loadgen;

import io.github.airajena.prahari.core.decision.DecisionRequest;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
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

    private final Function<DecisionRequest, Answer> engine;
    private final ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor();
    private final LatencyTimeline latency;
    private final LatencyTimeline lag;
    private final LongAdder fallbacks = new LongAdder();
    private final LongAdder unanswered = new LongAdder();
    private final LongAdder errors = new LongAdder();
    private final LongAdder finished = new LongAdder();
    private long sent;
    private long startNanos;
    private boolean started;

    /** @param engine answers one request; called on many threads at once */
    public OpenLoopSender(Function<DecisionRequest, Answer> engine) {
        this(engine, new LatencyTimeline(), new LatencyTimeline());
    }

    /**
     * @param latency gets the time of every answer, under the time its request was planned for
     * @param lag gets how late every request was sent
     */
    public OpenLoopSender(Function<DecisionRequest, Answer> engine, LatencyTimeline latency, LatencyTimeline lag) {
        this.engine = engine;
        this.latency = latency;
        this.lag = lag;
    }

    @Override
    public CompletableFuture<Answer> send(long offsetMicros, DecisionRequest request) {
        if (!started) {
            started = true;
            startNanos = System.nanoTime() - offsetMicros * 1_000;
        }
        long offset = offsetMicros * 1_000;
        long planned = startNanos + offset;
        long early;
        while ((early = planned - System.nanoTime()) > 0) {
            if (early > SPIN_NANOS) {
                LockSupport.parkNanos(early - SPIN_NANOS);
            } else {
                Thread.onSpinWait();
            }
        }
        lag.record(offset, -early);
        sent++;
        return CompletableFuture.supplyAsync(
                () -> {
                    Answer answer = null;
                    try {
                        answer = engine.apply(request);
                        return answer;
                    } finally {
                        latency.record(offset, System.nanoTime() - planned);
                        count(offset, answer);
                        finished.increment();
                    }
                },
                calls);
    }

    private void count(long offset, Answer answer) {
        if (latency.isWarmUp(offset)) {
            return;
        }
        if (answer == null) {
            errors.increment();
        } else if (answer.source() == Answer.Source.FALLBACK) {
            fallbacks.increment();
        } else if (answer.source() == Answer.Source.CLIENT_FALLBACK) {
            unanswered.increment();
        }
    }

    @Override
    public void close() {
        calls.close();
    }

    /** Nanoseconds from planned time to answer, without the warm-up. Complete after {@link #close}. */
    public Histogram latency() {
        return latency.measured();
    }

    /** Nanoseconds from planned time to when the request was really sent, without the warm-up. */
    public Histogram lag() {
        return lag.measured();
    }

    /**
     * Requests without an answer yet. This sender never slows down, so if nobody looks at this, an engine that cannot
     * keep up fills the memory with them. Only for the thread that sends.
     */
    public long waiting() {
        return sent - finished.sum();
    }

    /** Answers that Prahari gave without its rules, after the warm-up. */
    public long fallbacks() {
        return fallbacks.sum();
    }

    /** Requests that Prahari did not answer, after the warm-up. */
    public long unanswered() {
        return unanswered.sum();
    }

    /** Requests that ended in an exception, after the warm-up. */
    public long errors() {
        return errors.sum();
    }
}
