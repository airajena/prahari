package io.github.airajena.prahari.sim;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.MonotonicClock;
import io.github.airajena.prahari.core.decision.Sequencer;
import java.util.Arrays;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * Sends 100,000 made-up requests to an in-process engine at a fixed 5,000 per second and prints what
 * was decided and how long it took. Then does it again with one shard stalled.
 *
 * <p>Requests leave on a fixed schedule, one virtual thread each, whether or not earlier ones have
 * finished. "From schedule" latency therefore includes any queueing a slow engine causes; "engine"
 * latency covers only the {@code decide} call.
 *
 * <p>Run with {@code ./gradlew :prahari-sim:decisionDemo}. This is a first look, not a benchmark: the
 * sender, the engine and everything else on the laptop share the same cores.
 */
public final class DecisionDemo {

    private static final int REQUESTS = 100_000;
    private static final int WARM_UP = 100_000;
    private static final int PER_SECOND = 5_000;

    private DecisionDemo() {}

    public static void main(String[] args) throws Exception {
        run("All shards healthy", false);
        run("Shard 0 stalled", true);
    }

    private static void run(String title, boolean stallShardZero) throws Exception {
        AtomicBoolean stalled = new AtomicBoolean();
        FaultHooks hooks = new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                while (shardId == 0 && stalled.get()) {
                    LockSupport.parkNanos(1_000_000);
                }
            }
        };
        EngineConfig config = EngineConfig.defaults();
        DecisionEngine engine = new DecisionEngine(
                config,
                SampleTraffic.rules(),
                SampleTraffic.profiles(),
                new Sequencer(new MonotonicClock(0), 0),
                hooks);
        engine.start();
        AtomicBoolean running = new AtomicBoolean(true);
        LongAdder recorded = new LongAdder();
        Thread journal = Thread.ofPlatform().daemon().name("demo-journal").start(() -> {
            while (true) {
                boolean last = !running.get();
                if (engine.journal().poll() != null) {
                    recorded.increment();
                } else if (last) {
                    return;
                } else {
                    LockSupport.parkNanos(50_000);
                }
            }
        });

        Random random = new Random(7);
        send(engine, SampleTraffic.traffic(random, "warm", WARM_UP), PER_SECOND * 4);
        stalled.set(stallShardZero);
        Results results = send(engine, SampleTraffic.traffic(random, "run", REQUESTS), PER_SECOND);

        System.out.printf(
                "%n== %s: %,d requests at %,d/s, %d shards ==%n", title, REQUESTS, PER_SECOND, config.shardCount());
        Map<String, Integer> mix = new TreeMap<>();
        for (Decision d : results.decisions) {
            mix.merge("action    " + d.action(), 1, Integer::sum);
            if (d.reasons().isEmpty()) {
                mix.merge("reason    (none)", 1, Integer::sum);
            }
            d.reasons().forEach(r -> mix.merge("reason    " + r, 1, Integer::sum));
        }
        mix.forEach((what, count) -> System.out.printf("%-38s %,8d  %6.2f%%%n", what, count, 100.0 * count / REQUESTS));
        print("engine latency", results.engineNanos);
        print("latency from schedule", results.scheduleNanos);

        stalled.set(false);
        engine.close();
        running.set(false);
        journal.join();
        System.out.printf(
                "journal records %,d + unrecorded overloads %,d = %,d requests, warm-up included%n",
                recorded.sum(), engine.unrecordedOverloads(), recorded.sum() + engine.unrecordedOverloads());
    }

    private record Results(Decision[] decisions, long[] engineNanos, long[] scheduleNanos) {}

    private static Results send(DecisionEngine engine, DecisionRequest[] requests, int perSecond) throws Exception {
        int n = requests.length;
        Results results = new Results(new Decision[n], new long[n], new long[n]);
        CountDownLatch done = new CountDownLatch(n);
        long gap = 1_000_000_000L / perSecond;
        long start = System.nanoTime();
        for (int i = 0; i < n; i++) {
            int index = i;
            long scheduled = start + i * gap;
            while (System.nanoTime() < scheduled) {
                Thread.onSpinWait();
            }
            Thread.ofVirtual().start(() -> {
                long from = System.nanoTime();
                results.decisions[index] = engine.decide(requests[index]);
                long to = System.nanoTime();
                results.engineNanos[index] = to - from;
                results.scheduleNanos[index] = to - scheduled;
                done.countDown();
            });
        }
        done.await();
        return results;
    }

    private static void print(String name, long[] nanos) {
        long[] sorted = nanos.clone();
        Arrays.sort(sorted);
        System.out.printf(
                "%-22s p50 %,8.0f µs   p99 %,8.0f µs   p99.9 %,8.0f µs   max %,8.0f µs%n",
                name, at(sorted, 0.50), at(sorted, 0.99), at(sorted, 0.999), at(sorted, 1));
    }

    private static double at(long[] sorted, double quantile) {
        return sorted[(int) Math.min(sorted.length - 1L, (long) (quantile * sorted.length))] / 1_000.0;
    }
}
