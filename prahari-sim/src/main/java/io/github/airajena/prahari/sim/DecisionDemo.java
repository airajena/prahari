package io.github.airajena.prahari.sim;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.MonotonicClock;
import io.github.airajena.prahari.core.decision.Sequencer;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.sim.loadgen.Answer;
import io.github.airajena.prahari.sim.loadgen.OpenLoopSender;
import io.github.airajena.prahari.sim.traffic.PlannedRequest;
import io.github.airajena.prahari.sim.traffic.Population;
import io.github.airajena.prahari.sim.traffic.Traffic;
import io.github.airajena.prahari.sim.traffic.TrafficConfig;
import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import org.HdrHistogram.ConcurrentHistogram;
import org.HdrHistogram.Histogram;

/**
 * Sends 100,000 simulated requests to an in-process engine at a fixed 5,000 per second and prints what
 * was decided and how long it took. Then does it again with one shard stalled.
 *
 * <p>"From schedule" latency includes any queueing a slow engine causes; "engine" latency covers only the
 * {@code decide} call.
 *
 * <p>Run with {@code ./gradlew :prahari-sim:decisionDemo}. This is a first look, not a benchmark: the
 * sender, the engine and everything else on the laptop share the same cores.
 */
public final class DecisionDemo {

    private static final TrafficConfig WARM_UP = TrafficConfig.of(1, 20_000, Duration.ofSeconds(5));
    private static final TrafficConfig MEASURED = TrafficConfig.of(2, 5_000, Duration.ofSeconds(20));

    private DecisionDemo() {}

    public static void main(String[] args) throws Exception {
        Population population = new Population(7, 20_000);
        run("All shards healthy", population, false);
        run("Shard 0 stalled", population, true);
    }

    private static void run(String title, Population population, boolean stallShardZero) throws Exception {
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
        ProfileSet profiles = population.profileSet(1);
        DecisionEngine engine = new DecisionEngine(
                config, StandardRules.compile(1), profiles, new Sequencer(new MonotonicClock(0), 0), hooks);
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

        Results warmUp = send(engine, new Traffic(population, WARM_UP));
        stalled.set(stallShardZero);
        Results results = send(engine, new Traffic(population, MEASURED));

        long requests = results.engine.getTotalCount();
        System.out.printf(
                "%n== %s: %,d requests at %,d/s, %d shards ==%n",
                title, requests, MEASURED.rate(), config.shardCount());
        results.mix.forEach((what, count) ->
                System.out.printf("%-42s %,8d  %6.2f%%%n", what, count.sum(), 100.0 * count.sum() / requests));
        print("engine latency", results.engine);
        print("latency from schedule", results.sender.latency());
        print("sender lag", results.sender.lag());

        stalled.set(false);
        engine.close();
        running.set(false);
        journal.join();
        System.out.printf(
                "journal records %,d + unrecorded overloads %,d = %,d requests, warm-up included (%,d)%n",
                recorded.sum(),
                engine.unrecordedOverloads(),
                recorded.sum() + engine.unrecordedOverloads(),
                requests + warmUp.engine.getTotalCount());
    }

    private record Results(Map<String, LongAdder> mix, Histogram engine, OpenLoopSender sender) {}

    private static Results send(DecisionEngine engine, Traffic traffic) {
        Map<String, LongAdder> mix = new ConcurrentHashMap<>();
        Histogram latency = new ConcurrentHistogram(3);
        OpenLoopSender sender = new OpenLoopSender(request -> {
            long from = System.nanoTime();
            try {
                return Answer.of(engine.decide(request));
            } finally {
                latency.recordValue(System.nanoTime() - from);
            }
        });
        while (traffic.hasNext()) {
            PlannedRequest next = traffic.next();
            sender.send(next.offsetMicros(), next.request()).thenAccept(d -> {
                add(mix, "action    " + d.action());
                if (d.reasons().isEmpty()) {
                    add(mix, "reason    (none)");
                }
                d.reasons().forEach(r -> add(mix, "reason    " + r));
            });
        }
        sender.close();
        return new Results(new TreeMap<>(mix), latency, sender);
    }

    private static void add(Map<String, LongAdder> mix, String what) {
        mix.computeIfAbsent(what, w -> new LongAdder()).increment();
    }

    private static void print(String name, Histogram nanos) {
        System.out.printf(
                "%-22s p50 %,8.0f µs   p99 %,8.0f µs   p99.9 %,8.0f µs   max %,8.0f µs%n",
                name, at(nanos, 50), at(nanos, 99), at(nanos, 99.9), at(nanos, 100));
    }

    private static double at(Histogram nanos, double percentile) {
        return nanos.getValueAtPercentile(percentile) / 1_000.0;
    }
}
