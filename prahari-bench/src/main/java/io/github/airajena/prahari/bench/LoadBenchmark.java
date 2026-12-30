package io.github.airajena.prahari.bench;

import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.sim.loadgen.LatencyTimeline;
import io.github.airajena.prahari.sim.loadgen.OpenLoopSender;
import io.github.airajena.prahari.sim.traffic.PlannedRequest;
import io.github.airajena.prahari.sim.traffic.Population;
import io.github.airajena.prahari.sim.traffic.Traffic;
import io.github.airajena.prahari.sim.traffic.TrafficConfig;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * One run of the load harness (09 §3): simulated traffic at a fixed rate against the whole engine, a running
 * server, or one way to keep counters. Prints one line and adds it to {@code runs.csv}.
 *
 * <p>Run it through {@code prahari-bench/scripts/run.sh}, which starts a new JVM for every run and writes down
 * the environment.
 *
 * <ul>
 *   <li>{@code --out}, {@code --experiment}, {@code --config}, {@code --run}: where the result belongs
 *   <li>{@code --level engine|counters|grpc}
 *   <li>{@code --rate} requests per second, {@code --warm-up} and {@code --seconds} in seconds
 *   <li>{@code --threads}: only for counters. No fixed rate, but this many threads as fast as they can
 *   <li>{@code engine}: {@code --shards --queue --commit-millis --commit-records --publish-every-millis
 *       --recover-from <journal> --sample-allocations true}
 *   <li>{@code engine}, for hot keys: {@code --hot-percent} of all requests go to one payee, {@code --split-hot true}
 *       spreads its counters over all shards, and every shard message takes {@code --shard-micros} longer
 *   <li>{@code counters}: {@code --store shards|shards-by-user|locks|map|redis --shards --redis <uri>}
 *   <li>{@code grpc}: {@code --target <host:port>}
 * </ul>
 */
public final class LoadBenchmark {

    static final String HOT_PAYEE = "ONE-GIANT-PAYEE";

    private LoadBenchmark() {}

    public static void main(String[] args) throws Exception {
        Options options = new Options(args);
        String level = options.text("level");
        int rate = options.number("rate", 0);
        int threads = options.number("threads", 0);
        Duration warmUp = Duration.ofSeconds(options.number("warm-up", 10));
        Duration measured = Duration.ofSeconds(options.number("seconds", 20));
        RunLog log = new RunLog(
                options.path("out"),
                options.text("experiment"),
                level,
                options.text("config"),
                rate,
                options.number("run", 1));
        // The same people in every run, but other payments for each rate and run. All configurations get the same
        // ones, except on a running server: it would refuse a request ID that it knows from an earlier run.
        long seed = rate * 100L
                + log.run()
                + (level.equals("grpc") ? (long) log.config().hashCode() << 32 : 0);
        Population population = new Population(7, options.number("users", 200_000));
        try (Target target = switch (level) {
            case "engine" -> new EngineTarget(options, population);
            case "counters" -> new CounterTarget(options);
            case "grpc" -> new GrpcTarget(options);
            default -> throw new IllegalArgumentException("unknown level: " + level);
        }) {
            int hotPercent = options.number("hot-percent", 0);
            options.refuseLeftovers();
            if (threads > 0) {
                flatOut(target, population, seed, threads, warmUp, measured, log);
            } else {
                atFixedRate(target, population, seed, rate, hotPercent, warmUp, measured, log);
            }
        }
        System.exit(0); // clients leave threads behind
    }

    private static void atFixedRate(
            Target target,
            Population population,
            long seed,
            int rate,
            int hotPercent,
            Duration warmUp,
            Duration measured,
            RunLog log)
            throws Exception {
        Random hot = new Random(seed);
        Duration all = warmUp.plus(measured);
        Traffic traffic = new Traffic(population, TrafficConfig.of(seed, rate, all));
        LatencyTimeline latency = new LatencyTimeline(all, warmUp);
        OpenLoopSender sender = new OpenLoopSender(target::answer, latency, new LatencyTimeline(all, warmUp));
        // This thread is the clock of the experiment. At normal priority Windows took the processor away from it for
        // up to 30 ms now and then, with most processors idle (09 §7.3).
        Thread.currentThread().setPriority(Thread.MAX_PRIORITY);
        boolean warm = false;
        // The rate grows during the first half of the warm-up. A cold JVM that gets everything at once falls so far
        // behind that the run would show its start and not what it can do.
        double rampMicros = Math.max(1, warmUp.toNanos() / 1_000.0 / 2);
        double due = 0;
        while (traffic.hasNext()) {
            PlannedRequest next = traffic.next();
            due += Math.min(1, next.offsetMicros() / rampMicros);
            if (due < 1) {
                continue;
            }
            due -= 1;
            if (!warm && next.offsetMicros() >= warmUp.toNanos() / 1_000) {
                warm = true;
                target.startMeasuring();
            }
            DecisionRequest request =
                    hot.nextInt(100) < hotPercent ? withPayee(next.request(), HOT_PAYEE) : next.request();
            var _ = sender.send(next.offsetMicros(), request);
            if (sender.waiting() > rate) { // a second behind, the most that a caller waits (09 D-2)
                log.writeOverload(next.offsetMicros() / 1_000_000);
                System.exit(0);
            }
        }
        var notes = target.notes();
        sender.close();
        log.write(sender, latency, target.inside(), measured.toNanos() / 1e9, notes);
    }

    private static DecisionRequest withPayee(DecisionRequest r, String payeeId) {
        return new DecisionRequest(
                r.requestId(),
                r.checkpoint(),
                r.userId(),
                r.deviceId(),
                payeeId,
                r.amountPaise(),
                r.merchantCategory(),
                r.deviceIsNew(),
                r.payeeIsNew(),
                r.clientTimeMicros(),
                r.metadata());
    }

    /** How much is possible: every thread sends its next request as soon as it has the last answer. */
    private static void flatOut(
            Target target,
            Population population,
            long seed,
            int threads,
            Duration warmUp,
            Duration measured,
            RunLog log)
            throws Exception {
        Traffic traffic = new Traffic(population, TrafficConfig.of(seed, 10_000, Duration.ofSeconds(20)));
        List<DecisionRequest> made = new ArrayList<>();
        traffic.forEachRemaining(planned -> made.add(planned.request()));
        DecisionRequest[] requests = made.toArray(new DecisionRequest[0]);
        LongAdder done = new LongAdder();
        AtomicBoolean stop = new AtomicBoolean();
        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int from = (int) ((long) requests.length * t / threads);
            workers.add(Thread.ofPlatform().start(() -> {
                for (int i = from; !stop.get(); i = (i + 1) % requests.length) {
                    target.answer(requests[i]);
                    done.increment();
                }
            }));
        }
        Thread.sleep(warmUp);
        target.startMeasuring();
        long before = done.sum();
        long began = System.nanoTime();
        Thread.sleep(measured);
        long count = done.sum() - before;
        double seconds = (System.nanoTime() - began) / 1e9;
        var notes = target.notes();
        stop.set(true);
        for (Thread worker : workers) {
            worker.join();
        }
        log.writeThroughput(count, count / seconds, notes);
    }
}
