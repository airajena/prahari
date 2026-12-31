package io.github.airajena.prahari.bench;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.sim.loadgen.OutcomeSender;
import io.github.airajena.prahari.sim.loadgen.PrahariClient;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import org.HdrHistogram.Histogram;

/**
 * How long until a decision knows what became of a payment (09, Experiment 12)? Sends outcomes to Kafka at a fixed
 * rate. Now and then one of them is a failure of a user who has none yet, and that user keeps asking until the answer
 * changes. Afterwards it sends many outcomes at once and waits until Prahari has counted all of them.
 *
 * <p>Needs a running Prahari with the live rule {@value #RULE}, {@code failed_count(user, 1h) >= 1}.
 */
final class OutcomeBenchmark {

    private static final String RULE = "BENCH_FAILED";
    private static final Duration BETWEEN_PROBES = Duration.ofMillis(40);
    private static final Duration PATIENCE = Duration.ofSeconds(30);
    private static final int USERS = 50_000;
    private static final String COUNTED = "prahari_outcome_events_total{";

    private final PrahariClient prahari;
    private final OutcomeSender outcomes;
    private final HttpClient http = HttpClient.newHttpClient();
    private final URI metrics;
    private final String run;
    /** In every name, because the server knows the users and requests of the run before. */
    private final long began = System.currentTimeMillis();

    private final AtomicLong requests = new AtomicLong();

    private OutcomeBenchmark(Options options) throws IOException, InterruptedException {
        prahari = new PrahariClient(options.text("target"));
        prahari.requireServing(Duration.ofSeconds(30));
        PrahariClient.warmUp();
        outcomes = new OutcomeSender(options.text("kafka"));
        metrics = URI.create(options.text("metrics"));
        run = options.text("run");
    }

    public static void main(String[] args) throws Exception {
        Options options = new Options(args);
        Path summary = options.path("summary");
        if (summary != null) {
            summarize(summary);
            return;
        }
        Path csv = Path.of(options.text("out"));
        int[] rates = Arrays.stream(options.text("rates", "100 1000 5000").split(" "))
                .mapToInt(Integer::parseInt)
                .toArray();
        int seconds = options.number("seconds", 10);
        int backlog = options.number("backlog", 200_000);
        OutcomeBenchmark benchmark = new OutcomeBenchmark(options);
        options.refuseLeftovers();

        List<String> lines = new ArrayList<>();
        benchmark.lag(1_000, 5); // warm-up
        for (int rate : rates) {
            Histogram micros = benchmark.lag(rate, seconds);
            lines.add("%s,lag,%d,%d,%d,%d,%d"
                    .formatted(
                            benchmark.run,
                            rate,
                            micros.getTotalCount(),
                            micros.getValueAtPercentile(50),
                            micros.getValueAtPercentile(99),
                            micros.getMaxValue()));
        }
        lines.add("%s,backlog,%d,1,%2$d,0,0".formatted(benchmark.run, benchmark.countedPerSecond(backlog)));
        if (Files.notExists(csv)) {
            Files.writeString(csv, "run,what,outcomes_per_second,values,p50_micros,p99_micros,max_micros\n");
        }
        Files.write(csv, lines, StandardOpenOption.APPEND);
        lines.forEach(System.out::println);
        System.exit(0); // closing the sender would wait for payments that nobody made
    }

    /** From before an outcome is sent until the first answer that knows it. */
    private Histogram lag(int rate, int seconds) {
        Histogram micros = new Histogram(TimeUnit.MINUTES.toMicros(1), 3);
        long start = System.nanoTime();
        Thread others = Thread.ofPlatform().start(() -> {
            long total = (long) rate * seconds;
            for (long i = 0; i < total; i++) {
                long at = start + i * 1_000_000_000L / rate;
                while (at - System.nanoTime() > 0) {
                    LockSupport.parkNanos(at - System.nanoTime());
                }
                outcomes.send(payment("other-" + i % USERS), EventType.SUCCESS, Instant.now());
            }
        });
        for (int i = 0; System.nanoTime() - start < TimeUnit.SECONDS.toNanos(seconds); i++) {
            DecisionRequest payment = payment("probe-" + began + "-" + requests.get());
            require(!isKnown(payment.userId()), "nobody failed yet, but the rule matches");
            long sent = System.nanoTime();
            outcomes.send(payment, EventType.FAILED, Instant.now());
            while (!isKnown(payment.userId())) {
                require(System.nanoTime() - sent < PATIENCE.toNanos(), "the outcome never arrived");
            }
            micros.recordValue((System.nanoTime() - sent) / 1_000);
            LockSupport.parkNanos(BETWEEN_PROBES.toNanos());
        }
        try {
            others.join();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        return micros;
    }

    private boolean isKnown(String user) {
        return prahari.apply(payment(user)).reasons().contains(RULE);
    }

    /** Sends as fast as Kafka takes them. The time ends when Prahari has counted the last one. */
    private long countedPerSecond(int count) throws IOException, InterruptedException {
        long before = counted();
        long start = System.nanoTime();
        for (int i = 0; i < count; i++) {
            outcomes.send(payment("other-" + i % USERS), EventType.SUCCESS, Instant.now());
        }
        while (counted() < before + count) {
            require(System.nanoTime() - start < 10 * PATIENCE.toNanos(), "not all outcomes were counted");
            LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
        }
        return Math.round(count * 1e9 / (System.nanoTime() - start));
    }

    private long counted() throws IOException, InterruptedException {
        String text = http.send(HttpRequest.newBuilder(metrics).build(), HttpResponse.BodyHandlers.ofString())
                .body();
        return text.lines()
                .filter(line -> line.startsWith(COUNTED))
                .mapToLong(line -> (long) Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)))
                .sum();
    }

    private DecisionRequest payment(String user) {
        return new DecisionRequest(
                "outcome-" + began + "-" + requests.incrementAndGet(),
                Checkpoint.PAYMENT,
                user,
                "D-" + user,
                "P-" + Math.floorMod(user.hashCode(), 1_000),
                50_000,
                "",
                false,
                false,
                0,
                Map.of());
    }

    private static void require(boolean holds, String otherwise) {
        if (!holds) {
            throw new IllegalStateException(otherwise);
        }
    }

    private static void summarize(Path csv) throws IOException {
        Map<Integer, List<double[]>> lag = new TreeMap<>();
        List<Double> perSecond = new ArrayList<>();
        for (String line : Files.readAllLines(csv).stream().skip(1).toList()) {
            String[] cells = line.split(",");
            if (cells[1].equals("backlog")) {
                perSecond.add(Double.parseDouble(cells[2]));
            } else {
                lag.computeIfAbsent(Integer.parseInt(cells[2]), _ -> new ArrayList<>())
                        .add(new double[] {
                            Double.parseDouble(cells[4]) / 1_000,
                            Double.parseDouble(cells[5]) / 1_000,
                            Double.parseDouble(cells[6]) / 1_000
                        });
            }
        }
        StringBuilder text = new StringBuilder("""
                # Results: outcomes

                Made by `OutcomeBenchmark` from `outcomes.csv`. Milliseconds from sending an outcome to Kafka until the \
                first decision that knows it: the median of the runs, in brackets the lowest and highest. The sender \
                collects messages for up to 5 ms, and that is part of it.

                | Outcomes per second | p50 | p99 | Longest | Runs |
                |---|---|---|---|---|
                """);
        lag.forEach((rate, runs) -> text.append("| %,d | %s | %s | %s | %d |%n"
                .formatted(rate, spread(runs, 0), spread(runs, 1), spread(runs, 2), runs.size())));
        text.append("""

                Many outcomes at once, as after a pause of the feed: **%,.0f per second** (%,.0f–%,.0f).

                Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
                """.formatted(
                        median(perSecond),
                        perSecond.stream().min(Double::compare).orElseThrow(),
                        perSecond.stream().max(Double::compare).orElseThrow()));
        Files.writeString(csv.resolveSibling("summary.md"), text.toString().replace("\r\n", "\n"));
    }

    private static String spread(List<double[]> runs, int column) {
        List<Double> values = runs.stream().map(run -> run[column]).toList();
        return "%.1f (%.1f–%.1f)"
                .formatted(
                        median(values),
                        values.stream().min(Double::compare).orElseThrow(),
                        values.stream().max(Double::compare).orElseThrow());
    }

    private static double median(List<Double> values) {
        return values.stream().sorted().toList().get(values.size() / 2);
    }
}
