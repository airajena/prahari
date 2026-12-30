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
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * How long a restart takes: writes a journal of up to 24 hours, with snapshots 5 minutes before its end, and
 * then recovers from it (NFR-8: 5 million decisions in under 60 s, NFR-9: 5 times faster with snapshots).
 * Five minutes is as old as snapshots get.
 *
 * <p>Options, all with a default: {@code --rate <decisions per second> --hours <hours> --dir <where to keep the
 * journal for the next time> --use full,snapshots --out <csv file>}. Without {@code --dir} it needs about 2 GB in
 * the temporary directory, which it deletes afterwards; with it, and without {@code --use}, it only writes. {@code --chart <csv file>} draws what is in that file.
 *
 * <p>The journal was just written, so the operating system probably still has it in memory: a cold start
 * also has to read it from disk.
 */
public final class RecoveryBenchmark {

    private static final int USERS = 200_000;
    private static final Duration SNAPSHOT_AGE = Duration.ofMinutes(5);

    private RecoveryBenchmark() {}

    public static void main(String[] args) throws Exception {
        Options options = new Options(args);
        Path csv = options.path("chart");
        if (csv != null) {
            chart(csv);
            return;
        }
        int hours = options.number("hours", 24);
        int rate = options.number("rate", 58);
        Path kept = options.path("dir");
        List<String> uses = List.of(
                options.text("use", kept == null ? "full,snapshots" : "").split(","));
        Path out = options.path("out");
        options.refuseLeftovers();
        Path dir = kept == null ? Files.createTempDirectory("prahari-recovery-bench") : Files.createDirectories(kept);
        try {
            EngineConfig config = new EngineConfig(6, QueueType.DEFAULT, 1_024, 65_536);
            Population population = new Population(7, USERS);
            ProfileSet profiles = population.profileSet(1);
            RuleSet rules = StandardRules.compile(1);
            if (isEmpty(dir)) {
                write(dir, config, rules, profiles, population, rate, Duration.ofHours(hours));
            }
            for (String use : uses) {
                if (!use.isEmpty()) {
                    recover(dir, config, rules, profiles, use, hours, out);
                }
            }
        } finally {
            if (kept == null) {
                EngineTarget.deleteAll(dir);
            }
        }
    }

    private static void recover(
            Path dir, EngineConfig config, RuleSet rules, ProfileSet profiles, String use, int hours, Path out)
            throws IOException {
        Path snapshots = use.equals("snapshots") ? dir.resolve("snapshots") : null;
        long from = System.nanoTime();
        Recovery recovery = Recovery.run(dir, snapshots, RuleSetHistory.of(rules), percent -> {});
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
        if (snapshots != null && report.snapshots() == 0) {
            throw new IllegalStateException("the snapshots were not used: " + report.snapshotProblems());
        }
        System.out.printf(
                "%d h, %s: ready in %.2f s with %d snapshots and %,d decisions replayed, %,d answers remembered,"
                        + " %d gaps, %,d counter keys, %,d MB of heap after a collection%n",
                hours,
                use,
                seconds,
                report.snapshots(),
                report.decisions(),
                report.answersRemembered(),
                report.gaps().size(),
                keys,
                heap >> 20);
        if (out != null) {
            if (!Files.exists(out)) {
                Files.writeString(out, "hours,use,seconds,replayed,answers,keys,heapMegaBytes\n");
            }
            Files.writeString(
                    out,
                    String.format(
                            Locale.ROOT,
                            "%d,%s,%.3f,%d,%d,%d,%d%n",
                            hours,
                            use,
                            seconds,
                            report.decisions(),
                            report.answersRemembered(),
                            keys,
                            heap >> 20),
                    StandardOpenOption.APPEND);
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
            Path dir,
            EngineConfig config,
            RuleSet rules,
            ProfileSet profiles,
            Population population,
            int perSecond,
            Duration length)
            throws IOException {
        long from = System.nanoTime();
        Traffic traffic = new Traffic(population, TrafficConfig.of(7, perSecond, length));
        long snapshotAt = length.minus(SNAPSHOT_AGE).toNanos() / 1_000;
        boolean taken = false;
        long decisions = 0;
        try (FastForwardSender sender =
                new FastForwardSender(config, rules, profiles, Instant.now().minus(length), dir)) {
            while (traffic.hasNext()) {
                PlannedRequest next = traffic.next();
                if (!taken && next.offsetMicros() >= snapshotAt) {
                    sender.takeSnapshots();
                    taken = true;
                }
                sender.send(next.offsetMicros(), next.request());
                decisions++;
            }
        }
        System.out.printf(
                "wrote %,d decisions over %d h, %,d MB, and %,d MB of snapshots, in %.1f s%n",
                decisions,
                length.toHours(),
                megabytes(dir, ".seg"),
                megabytes(dir, ".snap"),
                (System.nanoTime() - from) / 1e9);
    }

    private static long megabytes(Path dir, String suffix) throws IOException {
        long bytes = 0;
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path file : files.filter(f -> f.toString().endsWith(suffix)).toList()) {
                bytes += Files.size(file);
            }
        }
        return bytes >> 20;
    }

    /** Median recovery time by length of the journal, with and without snapshots, as a table and a chart. */
    private static void chart(Path csv) throws IOException {
        Map<String, TreeMap<Integer, List<Double>>> runs = new TreeMap<>();
        for (String line : Files.readAllLines(csv).stream().skip(1).toList()) {
            String[] fields = line.split(",");
            runs.computeIfAbsent(fields[1], _ -> new TreeMap<>())
                    .computeIfAbsent(Integer.valueOf(fields[0]), _ -> new ArrayList<>())
                    .add(Double.valueOf(fields[2]));
        }
        TreeMap<Integer, List<Double>> full = runs.get("full");
        TreeMap<Integer, List<Double>> fast = runs.get("snapshots");
        StringBuilder text = new StringBuilder(
                "# Results: recovery\n\nMade by `RecoveryBenchmark` from"
                        + " `recovery.csv`. Seconds until the engine is ready: the median, in brackets the lowest and"
                        + " highest.\n\n| Journal | Whole journal | With snapshots | Times faster | Runs |\n|---|---|---|---|---|\n");
        List<double[]> fullPoints = new ArrayList<>();
        List<double[]> fastPoints = new ArrayList<>();
        for (int hours : full.keySet()) {
            double slow = median(full.get(hours));
            double quick = median(fast.get(hours));
            text.append(String.format(
                    Locale.ROOT,
                    "| %d hours | %s | %s | %.1f | %d |%n",
                    hours,
                    range(full.get(hours)),
                    range(fast.get(hours)),
                    slow / quick,
                    full.get(hours).size()));
            fullPoints.add(new double[] {fullPoints.size(), slow * 1e6});
            fastPoints.add(new double[] {fastPoints.size(), quick * 1e6});
        }
        LineChart chart = new LineChart(
                "Time until ready after a crash, by length of the journal",
                "hours of journal",
                List.of(LineChart.Line.of("whole journal", fullPoints), LineChart.Line.of("snapshots", fastPoints)));
        Path charts = Files.createDirectories(csv.resolveSibling("charts"));
        Files.writeString(
                charts.resolve("recovery.svg"),
                chart.svg(full.keySet().stream().map(String::valueOf).toList()));
        text.append("\n![Time until ready by hours of journal](charts/recovery.svg)\n\nMachine: [env.txt](env.txt)."
                + " Again: [reproduce.sh](reproduce.sh).\n");
        Files.writeString(csv.resolveSibling("summary.md"), text.toString().replace("\r\n", "\n"));
    }

    private static double median(List<Double> values) {
        List<Double> sorted = values.stream().sorted().toList();
        return (sorted.get((sorted.size() - 1) / 2) + sorted.get(sorted.size() / 2)) / 2;
    }

    private static String range(List<Double> values) {
        List<Double> sorted = values.stream().sorted().toList();
        return String.format(Locale.ROOT, "%.2f (%.2f–%.2f)", median(values), sorted.getFirst(), sorted.getLast());
    }
}
