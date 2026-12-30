package io.github.airajena.prahari.bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.ToDoubleFunction;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.HistogramLogReader;

/**
 * Turns the {@code runs.csv} of one or more experiments into a {@code summary.md} and charts (09 §3.3, §6), so
 * that no number in a table is typed by hand.
 */
public final class Report {

    private static final double[] PERCENTILES = {50, 90, 99, 99.9, 99.99};

    /** One line of {@code runs.csv}. Latencies in microseconds; NaN where a run has none. */
    private record Run(Map<String, String> fields) {
        String text(String name) {
            return fields.getOrDefault(name, "");
        }

        double number(String name) {
            String value = text(name);
            return value.isEmpty() ? Double.NaN : Double.parseDouble(value);
        }

        /** More than a second behind, so the run was stopped. */
        boolean overloaded() {
            return notes().containsKey("overloadedAtSecond");
        }

        Map<String, Double> notes() {
            Map<String, Double> notes = new TreeMap<>();
            for (String note : text("notes").split(";")) {
                if (!note.isBlank()) {
                    String[] pair = note.split("=", 2);
                    notes.put(pair[0], Double.valueOf(pair[1]));
                }
            }
            return notes;
        }
    }

    private record Setting(String config, int rate) {}

    private final Path dir;
    private final Map<Setting, List<Run>> settings = new LinkedHashMap<>();

    private Report(Path dir) throws IOException {
        this.dir = dir;
        List<String> lines = Files.readAllLines(dir.resolve("runs.csv"));
        String[] names = lines.getFirst().split(",");
        List<Run> runs = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) {
            // The configuration may have a comma in it, all columns after it may not.
            String[] tail = line.split(",", -1);
            int extra = tail.length - names.length;
            Map<String, String> fields = new LinkedHashMap<>();
            for (int i = 0; i < names.length; i++) {
                String value = i < 2
                        ? tail[i]
                        : i == 2 ? String.join(",", Arrays.copyOfRange(tail, 2, 3 + extra)) : tail[i + extra];
                fields.put(names[i], value);
            }
            runs.add(new Run(fields));
        }
        for (Run run : runs) {
            if (run.number("run") > 0) { // run 0 only prepares something
                Setting setting = new Setting(run.text("config"), (int) run.number("rate"));
                settings.computeIfAbsent(setting, _ -> new ArrayList<>()).add(run);
            }
        }
    }

    public static void main(String[] args) throws IOException {
        for (String dir : args) {
            new Report(Path.of(dir)).write();
        }
    }

    private void write() throws IOException {
        List<Run> all = settings.values().stream().flatMap(List::stream).toList();
        String experiment = all.getFirst().text("experiment");
        String level = all.getFirst().text("level");
        StringBuilder text = new StringBuilder("# Results: " + experiment + "\n\nMade by `Report` from `runs.csv`. "
                + "Each number is the median of the runs, in brackets the lowest and highest. Latency counts from the "
                + "planned send time. Level: " + level + ".\n\n");
        if (settings.keySet().stream().anyMatch(s -> s.rate() > 0)) {
            latencyTable(text);
        }
        if (settings.keySet().stream().anyMatch(s -> s.rate() == 0)) {
            text.append("As many requests as possible, no fixed rate:\n\n| Configuration | Requests/s (min–max) |\n")
                    .append("|---|---|\n");
            settings.forEach((setting, runs) -> {
                if (setting.rate() == 0) {
                    text.append("| ")
                            .append(setting.config())
                            .append(" | ")
                            .append(range(runs, r -> r.number("perSecond"), Report::count))
                            .append(" |\n");
                }
            });
            text.append('\n');
        }
        notesTable(text);
        charts(text, experiment);
        text.append("Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).\n");
        Files.writeString(dir.resolve("summary.md"), text);
        System.out.println("wrote " + dir.resolve("summary.md"));
    }

    private void latencyTable(StringBuilder text) {
        text.append("| Configuration | Requests/s | p50 | p99 (min–max) | p99.9 (min–max) | max | inside p99 | "
                + "fallbacks | runs |\n|---|---|---|---|---|---|---|---|---|\n");
        boolean anyLate = false;
        for (Map.Entry<Setting, List<Run>> entry : settings.entrySet()) {
            List<Run> runs = entry.getValue();
            if (entry.getKey().rate() == 0) {
                continue;
            }
            long overloaded = runs.stream().filter(Run::overloaded).count();
            if (overloaded > 0) {
                text.append("| ")
                        .append(entry.getKey().config())
                        .append(" | ")
                        .append(count(entry.getKey().rate()))
                        .append(" | **overloaded** in ")
                        .append(overloaded)
                        .append(" of ")
                        .append(runs.size())
                        .append(" runs | | | | | | |\n");
                continue;
            }
            long late =
                    runs.stream().filter(r -> !r.text("valid").equals("true")).count();
            anyLate |= late > 0;
            double failed = runs.stream()
                            .mapToDouble(r -> r.number("fallbacks") + r.number("unanswered") + r.number("errors"))
                            .sum()
                    / runs.stream().mapToDouble(r -> r.number("requests")).sum();
            text.append("| ")
                    .append(entry.getKey().config())
                    .append(" | ")
                    .append(count(entry.getKey().rate()))
                    .append(late > 0 ? " *" : "")
                    .append(" | ")
                    .append(micros(median(runs, r -> r.number("p50Micros"))))
                    .append(" | ")
                    .append(range(runs, r -> r.number("p99Micros"), Report::micros))
                    .append(" | ")
                    .append(range(runs, r -> r.number("p999Micros"), Report::micros))
                    .append(" | ")
                    .append(micros(median(runs, r -> r.number("maxMicros"))))
                    .append(" | ")
                    .append(micros(median(runs, r -> r.number("insideP99Micros"))))
                    .append(" | ")
                    .append(String.format(Locale.ROOT, "%.3f%%", failed * 100))
                    .append(" | ")
                    .append(runs.size())
                    .append(" |\n");
        }
        text.append('\n');
        if (anyLate) {
            text.append("\\* In at least one run the sender itself was more than 1 ms late for one request in 1,000. "
                    + "Its delay counts as latency, so the real numbers are at most these.\n\n");
        }
    }

    private void notesTable(StringBuilder text) {
        Map<Setting, Map<String, Double>> values = new LinkedHashMap<>();
        TreeSet<String> names = new TreeSet<>();
        settings.forEach((setting, runs) -> {
            if (runs.stream().anyMatch(Run::overloaded)) {
                return;
            }
            Map<String, Double> medians = new TreeMap<>();
            for (String name : runs.getFirst().notes().keySet()) {
                medians.put(name, median(runs, r -> r.notes().getOrDefault(name, Double.NaN)));
            }
            names.addAll(medians.keySet());
            values.put(setting, medians);
        });
        if (names.isEmpty()) {
            return;
        }
        text.append("Other measurements, medians:\n\n| Configuration | Requests/s | ")
                .append(String.join(" | ", names))
                .append(" |\n|---|---|")
                .append("---|".repeat(names.size()))
                .append('\n');
        values.forEach((setting, medians) -> {
            text.append("| ")
                    .append(setting.config())
                    .append(" | ")
                    .append(setting.rate() == 0 ? "all it can" : count(setting.rate()))
                    .append(" |");
            for (String name : names) {
                Double value = medians.get(name);
                text.append(' ')
                        .append(value == null ? "" : value < 100 ? plain(value) : count(value))
                        .append(" |");
            }
            text.append('\n');
        });
        text.append('\n');
    }

    private void charts(StringBuilder text, String experiment) throws IOException {
        TreeSet<Integer> rates = new TreeSet<>();
        List<String> configs = new ArrayList<>();
        for (Setting setting : settings.keySet()) {
            if (setting.rate() > 0) {
                rates.add(setting.rate());
                if (!configs.contains(setting.config())) {
                    configs.add(setting.config());
                }
            }
        }
        if (rates.isEmpty()) {
            return;
        }
        Files.createDirectories(dir.resolve("charts"));
        if (rates.size() > 2) {
            List<LineChart.Line> lines = new ArrayList<>();
            if (configs.size() == 1) {
                Map<String, String> columns = new LinkedHashMap<>();
                columns.put("p99.9", "p999Micros");
                columns.put("p99", "p99Micros");
                columns.put("p50", "p50Micros");
                columns.forEach((name, column) -> lines.add(byRate(name, configs.getFirst(), rates, column)));
                add(text, "latency", new LineChart("Latency by request rate", "requests per second", lines), rates);
            } else {
                configs.forEach(config -> lines.add(byRate(config, config, rates, "p99Micros")));
                add(text, "p99", new LineChart("p99 latency by request rate", "requests per second", lines), rates);
            }
        }
        int rate = rates.contains(5_000) ? 5_000 : rates.first();
        List<LineChart.Line> tails = new ArrayList<>();
        List<LineChart.Line> seconds = new ArrayList<>();
        for (String config : configs) {
            List<Run> runs = settings.get(new Setting(config, rate));
            if (runs == null || runs.stream().anyMatch(Run::overloaded)) {
                continue;
            }
            Histogram merged = new Histogram(3);
            for (Run run : runs) {
                merged.add(read(raw(run) + ".hlog"));
            }
            double[] values = new double[PERCENTILES.length];
            double[] places = new double[PERCENTILES.length];
            for (int i = 0; i < values.length; i++) {
                values[i] = merged.getValueAtPercentile(PERCENTILES[i]) / 1e3;
                places[i] = i;
            }
            tails.add(new LineChart.Line(config, places, values));
            seconds.add(perSecond(config, runs.getFirst()));
        }
        String at = " at " + count(rate) + " requests per second";
        LineChart tail = new LineChart("Latency by percentile" + at + ", all runs together", "percentile", tails);
        Files.writeString(
                dir.resolve("charts/percentiles.svg"), tail.svg(List.of("p50", "p90", "p99", "p99.9", "p99.99")));
        text.append("![Latency by percentile](charts/percentiles.svg)\n\n");
        LineChart time = new LineChart("p99 of each second" + at + ", first run", "second of the run", seconds);
        Files.writeString(dir.resolve("charts/over-time.svg"), time.svg(null));
        text.append("![p99 of each second, warm-up included](charts/over-time.svg)\n\n");
        System.out.println(experiment + ": charts in " + dir.resolve("charts"));
    }

    private void add(StringBuilder text, String name, LineChart chart, TreeSet<Integer> rates) throws IOException {
        Files.writeString(
                dir.resolve("charts/" + name + ".svg"),
                chart.svg(rates.stream().map(Report::count).toList()));
        text.append("![Latency by request rate](charts/").append(name).append(".svg)\n\n");
    }

    /** Rates are spread evenly, because each is about double the one before. */
    private LineChart.Line byRate(String name, String config, TreeSet<Integer> rates, String column) {
        List<double[]> points = new ArrayList<>();
        int place = 0;
        for (int rate : rates) {
            List<Run> runs = settings.get(new Setting(config, rate));
            if (runs != null && runs.stream().noneMatch(Run::overloaded)) {
                points.add(new double[] {place, median(runs, r -> r.number(column))});
            }
            place++;
        }
        return LineChart.Line.of(name, points);
    }

    private LineChart.Line perSecond(String config, Run run) throws IOException {
        List<double[]> points = new ArrayList<>();
        List<String> lines = Files.readAllLines(dir.resolve("raw").resolve(raw(run) + ".seconds.csv"));
        for (String line : lines.subList(1, lines.size())) {
            String[] fields = line.split(",");
            if (!fields[1].equals("0")) {
                points.add(new double[] {Double.parseDouble(fields[0]), Double.parseDouble(fields[3])});
            }
        }
        return LineChart.Line.of(config, points);
    }

    private static String raw(Run run) {
        return RunLog.fileName(
                run.text("experiment"), run.text("level"), run.text("config"), (int) run.number("rate"), (int)
                        run.number("run"));
    }

    private Histogram read(String name) throws IOException {
        try (HistogramLogReader reader =
                new HistogramLogReader(dir.resolve("raw").resolve(name).toFile())) {
            while (reader.hasNext()) {
                if (reader.nextIntervalHistogram() instanceof Histogram histogram
                        && "latency".equals(histogram.getTag())) {
                    return histogram;
                }
            }
        }
        throw new IOException("no latencies in " + name);
    }

    private static double median(List<Run> runs, ToDoubleFunction<Run> value) {
        double[] sorted = runs.stream().mapToDouble(value).sorted().toArray();
        int middle = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[middle] : (sorted[middle - 1] + sorted[middle]) / 2;
    }

    private static String range(
            List<Run> runs, ToDoubleFunction<Run> value, java.util.function.DoubleFunction<String> format) {
        double[] sorted = runs.stream().mapToDouble(value).sorted().toArray();
        return format.apply(median(runs, value)) + " (" + format.apply(sorted[0]) + "–"
                + format.apply(sorted[sorted.length - 1]) + ")";
    }

    static String micros(double value) {
        if (Double.isNaN(value)) {
            return "";
        }
        return value < 1_000
                ? String.format(Locale.ROOT, "%.0f µs", value)
                : value < 100_000
                        ? String.format(Locale.ROOT, "%.1f ms", value / 1e3)
                        : value < 1e6
                                ? String.format(Locale.ROOT, "%.0f ms", value / 1e3)
                                : String.format(Locale.ROOT, "%.1f s", value / 1e6);
    }

    private static String count(double value) {
        return String.format(Locale.ROOT, "%,.0f", value);
    }

    private static String plain(double value) {
        return value == Math.rint(value) ? count(value) : String.format(Locale.ROOT, "%.2f", value);
    }
}
