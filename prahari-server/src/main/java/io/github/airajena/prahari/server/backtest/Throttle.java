package io.github.airajena.prahari.server.backtest;

import io.github.airajena.prahari.server.EngineHost;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * Keeps the work on the journal from slowing down live decisions (FR-43). Even on another core it would, so it
 * rests most of the time, and it steps back whenever a live shard falls behind.
 *
 * <p>For the one thread of {@link BacktestWorker}.
 */
@Component
class Throttle {

    private static final long BUSY_PAUSE_MILLIS = 50;

    /**
     * After this much work it rests {@link #REST_FACTOR} times as long. Without a rest, live p99 at 5,000
     * requests per second was a fifth higher (09 §7.2, entry 19).
     */
    private static final long WORK_NANOS = TimeUnit.MILLISECONDS.toNanos(5);

    private static final int REST_FACTOR = 3;

    private final EngineHost host;
    private final Counter restedSeconds;
    private long workingSince;

    Throttle(EngineHost host, MeterRegistry metrics) {
        this.host = host;
        this.restedSeconds = Counter.builder("prahari.backtest.throttled")
                .baseUnit("seconds")
                .register(metrics);
    }

    /** A new job begins. */
    void begin() {
        workingSince = System.nanoTime();
    }

    /** Call this after every little piece of work. Rests if it is time to. */
    void pace() {
        long worked = System.nanoTime() - workingSince;
        if (host.isBusy()) {
            rest(BUSY_PAUSE_MILLIS);
        } else if (worked > WORK_NANOS) {
            rest(TimeUnit.NANOSECONDS.toMillis(worked * REST_FACTOR));
        }
    }

    private void rest(long millis) {
        long from = System.nanoTime();
        pause(millis);
        workingSince = System.nanoTime();
        restedSeconds.increment((workingSince - from) / 1e9);
    }

    static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException("nobody interrupts this thread", e);
        }
    }
}
