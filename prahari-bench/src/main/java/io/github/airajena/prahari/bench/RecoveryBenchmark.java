package io.github.airajena.prahari.bench;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.replay.Recovery;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.sim.StandardRules;
import io.github.airajena.prahari.sim.loadgen.FastForwardSender;
import io.github.airajena.prahari.sim.traffic.PlannedRequest;
import io.github.airajena.prahari.sim.traffic.Population;
import io.github.airajena.prahari.sim.traffic.Traffic;
import io.github.airajena.prahari.sim.traffic.TrafficConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.stream.Stream;

/**
 * How long a restart takes: writes a journal of 5 million simulated decisions spread over 24 hours, then
 * recovers from it (NFR-8: under 60 s).
 *
 * <p>Run with {@code ./gradlew :prahari-bench:recoveryBenchmark}, or give another number of decisions per
 * second as argument (default 58). Needs about 1.5 GB in the temporary directory, which it deletes
 * afterwards. With a directory as second argument it keeps the journal there and uses it again next time.
 *
 * <p>The journal was just written, so the operating system probably still has it in memory: a cold start
 * also has to read it from disk.
 */
public final class RecoveryBenchmark {

    private static final int USERS = 200_000;
    private static final Duration DAY = Duration.ofHours(24);

    private RecoveryBenchmark() {}

    public static void main(String[] args) throws Exception {
        int perSecond = args.length > 0 ? Integer.parseInt(args[0]) : 58;
        boolean keep = args.length > 1;
        Path dir =
                keep ? Files.createDirectories(Path.of(args[1])) : Files.createTempDirectory("prahari-recovery-bench");
        try {
            EngineConfig config = new EngineConfig(6, QueueType.DEFAULT, 1_024, 65_536);
            Population population = new Population(7, USERS);
            ProfileSet profiles = population.profileSet(1);
            RuleSet rules = StandardRules.compile(1);
            if (isEmpty(dir)) {
                write(dir, config, rules, profiles, population, perSecond);
            }
            long from = System.nanoTime();
            Recovery recovery = Recovery.run(dir, RuleSetHistory.of(rules));
            DecisionEngine engine = recovery.engine(config, rules, profiles, FaultHooks.NONE);
            engine.start();
            double seconds = (System.nanoTime() - from) / 1e9;
            long heap = heapInUse();
            long keys = 0;
            for (int i = 0; i < engine.shards().size(); i++) {
                keys += engine.shards().shard(i).stats().keys();
            }
            engine.close();
            Recovery.Report report = recovery.report();
            System.out.printf(
                    "recovered %,d decisions in %.1f s (%,.0f per second), %,d answers remembered, %d gaps%n",
                    report.decisions(),
                    seconds,
                    report.decisions() / seconds,
                    report.answersRemembered(),
                    report.gaps().size());
            System.out.printf("%,d counter keys, %,d MB of heap in use after a collection%n", keys, heap >> 20);
        } finally {
            if (!keep) {
                try (Stream<Path> files = Files.list(dir)) {
                    for (Path file : files.toList()) {
                        Files.delete(file);
                    }
                }
                Files.delete(dir);
            }
        }
    }

    private static long heapInUse() {
        System.gc();
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    private static boolean isEmpty(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.findAny().isEmpty();
        }
    }

    private static void write(
            Path dir, EngineConfig config, RuleSet rules, ProfileSet profiles, Population population, int perSecond)
            throws IOException {
        long from = System.nanoTime();
        Traffic traffic = new Traffic(population, TrafficConfig.of(7, perSecond, DAY));
        long decisions = 0;
        try (FastForwardSender sender =
                new FastForwardSender(config, rules, profiles, Instant.now().minus(DAY), dir)) {
            while (traffic.hasNext()) {
                PlannedRequest next = traffic.next();
                sender.send(next.offsetMicros(), next.request());
                decisions++;
            }
        }
        long bytes = 0;
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                bytes += Files.size(file);
            }
        }
        System.out.printf(
                "wrote %,d decisions over 24 h, %,d MB, in %.1f s%n",
                decisions, bytes >> 20, (System.nanoTime() - from) / 1e9);
    }
}
