package io.github.airajena.prahari.bench;

import io.github.airajena.prahari.sim.loadgen.LatencyTimeline;
import io.github.airajena.prahari.sim.loadgen.OpenLoopSender;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.HistogramLogWriter;

/**
 * Writes what one run found into the folder of its experiment: a line in {@code runs.csv}, the whole
 * histograms in {@code raw/*.hlog}, and p50 and p99 for each second in {@code raw/*.seconds.csv}.
 *
 * @param config what is compared, such as {@code redis} or {@code 4 shards}
 */
record RunLog(Path dir, String experiment, String level, String config, int rate, int run) {

    private static final String HEADER = "experiment,level,config,rate,run,requests,p50Micros,p99Micros,p999Micros,"
            + "maxMicros,insideP50Micros,insideP99Micros,insideP999Micros,insideMaxMicros,lagP999Micros,valid,"
            + "fallbacks,unanswered,errors,perSecond,notes\n";

    void write(OpenLoopSender sender, LatencyTimeline seconds, Histogram inside, double took, Map<String, String> notes)
            throws IOException {
        Histogram latency = sender.latency();
        Histogram lag = sender.lag();
        double lagP999 = lag.getValueAtPercentile(99.9) / 1e3;
        boolean valid = lag.getValueAtPercentile(99.9) <= OpenLoopSender.MAX_LAG_NANOS;
        append(
                latency.getTotalCount(),
                percentiles(latency),
                inside == null ? ",,," : percentiles(inside),
                number(lagP999) + "," + valid,
                sender.fallbacks() + "," + sender.unanswered() + "," + sender.errors(),
                latency.getTotalCount() / took,
                notes);

        Path raw = Files.createDirectories(dir.resolve("raw"));
        try (PrintStream file = new PrintStream(raw.resolve(name() + ".hlog").toFile())) {
            HistogramLogWriter log = new HistogramLogWriter(file);
            log.outputLogFormatVersion();
            log.outputLegend();
            write(log, "latency", latency);
            write(log, "lag", lag);
            if (inside != null) {
                write(log, "inside", inside);
            }
        }
        StringBuilder lines = new StringBuilder("second,requests,p50Micros,p99Micros,maxMicros\n");
        for (int i = 0; i < seconds.size(); i++) {
            Histogram slot = seconds.slot(i);
            lines.append(i * seconds.slotLength().toSeconds())
                    .append(',')
                    .append(slot.getTotalCount())
                    .append(',')
                    .append(at(slot, 50))
                    .append(',')
                    .append(at(slot, 99))
                    .append(',')
                    .append(at(slot, 100))
                    .append('\n');
        }
        Files.writeString(raw.resolve(name() + ".seconds.csv"), lines);
    }

    /** A run that only asked how much is possible, so it has no latencies. */
    void writeThroughput(long requests, double perSecond, Map<String, String> notes) throws IOException {
        append(requests, ",,,", ",,,", ",true", "0,0,0", perSecond, notes);
    }

    /** The target fell so far behind that the run was stopped. Latencies would only say how long it ran. */
    void writeOverload(long second) throws IOException {
        append(0, ",,,", ",,,", ",false", "0,0,0", 0, Map.of("overloadedAtSecond", Long.toString(second)));
    }

    private void append(
            long requests,
            String latency,
            String inside,
            String lagAndValid,
            String failures,
            double perSecond,
            Map<String, String> notes)
            throws IOException {
        Files.createDirectories(dir);
        Path file = dir.resolve("runs.csv");
        if (!Files.exists(file)) {
            Files.writeString(file, HEADER);
        }
        String text = new TreeMap<>(notes)
                .entrySet().stream().map(n -> n.getKey() + "=" + n.getValue()).collect(Collectors.joining(";"));
        String line = String.join(
                        ",",
                        experiment,
                        level,
                        config,
                        Integer.toString(rate),
                        Integer.toString(run),
                        Long.toString(requests),
                        latency,
                        inside,
                        lagAndValid,
                        failures,
                        String.format(Locale.ROOT, "%.0f", perSecond),
                        text)
                + "\n";
        Files.writeString(file, line, StandardOpenOption.APPEND);
        System.out.print(line);
    }

    private String name() {
        return fileName(experiment, level, config, rate, run);
    }

    static String fileName(String experiment, String level, String config, int rate, int run) {
        return (experiment + "-" + level + "-" + config + "-" + rate + "-run" + run).replaceAll("[^A-Za-z0-9.-]+", "_");
    }

    private static void write(HistogramLogWriter log, String tag, Histogram histogram) {
        histogram.setTag(tag);
        log.outputIntervalHistogram(0, 0, histogram, 1_000);
    }

    private static String percentiles(Histogram nanos) {
        return at(nanos, 50) + "," + at(nanos, 99) + "," + at(nanos, 99.9) + "," + at(nanos, 100);
    }

    private static String at(Histogram nanos, double percentile) {
        return number(nanos.getValueAtPercentile(percentile) / 1e3);
    }

    private static String number(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }
}
