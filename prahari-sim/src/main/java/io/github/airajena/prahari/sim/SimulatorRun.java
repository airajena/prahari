package io.github.airajena.prahari.sim;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.MonotonicClock;
import io.github.airajena.prahari.core.decision.Sequencer;
import io.github.airajena.prahari.core.journal.JournalConfig;
import io.github.airajena.prahari.core.journal.JournalListener;
import io.github.airajena.prahari.core.journal.JournalWriter;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.sim.loadgen.Answer;
import io.github.airajena.prahari.sim.loadgen.FastForwardSender;
import io.github.airajena.prahari.sim.loadgen.OpenLoopSender;
import io.github.airajena.prahari.sim.loadgen.OutcomeSender;
import io.github.airajena.prahari.sim.loadgen.PrahariClient;
import io.github.airajena.prahari.sim.loadgen.Sender;
import io.github.airajena.prahari.sim.traffic.Aftermath;
import io.github.airajena.prahari.sim.traffic.Label;
import io.github.airajena.prahari.sim.traffic.PlannedRequest;
import io.github.airajena.prahari.sim.traffic.Population;
import io.github.airajena.prahari.sim.traffic.Scenario;
import io.github.airajena.prahari.sim.traffic.Traffic;
import io.github.airajena.prahari.sim.traffic.TrafficConfig;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.HistogramLogWriter;

/**
 * One simulator run: makes the traffic, sends the requests to Prahari, and writes the labels, the profiles
 * and a description of the run (10 §10).
 *
 * @param target where a running Prahari takes decisions, or {@code null} for an engine in this process
 * @param start time on the engine's clock when a fast-forward run begins; ignored in real time
 * @param out folder for this run's own files, or {@code null} for {@code runs/<run ID>}
 * @param labelsDir folder for the label file and the run file
 * @param outcomes Kafka that hears what became of the payments, or {@code null}. Only with a {@code target}
 * @param reportDelay how long it takes at most until somebody notices a fraud, and then until Kafka hears of it
 */
record SimulatorRun(
        Mode mode,
        String target,
        TrafficConfig config,
        int users,
        Instant start,
        Path out,
        Path labelsDir,
        String outcomes,
        Duration reportDelay) {

    enum Mode {
        REALTIME,
        FAST_FORWARD;

        String cliName() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }
    }

    record Result(String runId, Path out, Path labels, Path runFile, Outcomes outcomes) {}

    private static final DateTimeFormatter FILE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss'Z'").withZone(ZoneOffset.UTC);

    static final long PROFILE_VERSION = 1;
    static final long RULE_SET_VERSION = 1;

    /**
     * When a fast-forward run begins unless told otherwise: early enough to end about now, on a full two
     * hours. Counter buckets are at most two hours long, so every such start gives the same decisions.
     */
    static Instant defaultStart(Instant now, Duration duration) {
        long twoHours = Duration.ofHours(2).toSeconds();
        return Instant.ofEpochSecond(Math.floorDiv(now.minus(duration).getEpochSecond(), twoHours) * twoHours);
    }

    Result execute(PrintStream console) throws Exception {
        Instant now = Instant.now();
        String runId = FILE_TIME.format(now) + "-s" + config.seed();
        Path dir = out == null ? Path.of("runs", runId) : out;
        Path journal = dir.resolve("journal");
        if (Files.exists(journal)) {
            throw new IOException(journal + " already has a journal. Choose another --out folder");
        }
        Files.createDirectories(labelsDir);
        Path labelFile = labelsDir.resolve("labels-" + runId + ".csv");
        Path runFile = labelsDir.resolve("run-" + runId + ".json");

        Population population = new Population(config.seed(), users);
        OutputFiles.writeProfiles(population, dir.resolve("profiles"));
        Traffic traffic = new Traffic(population, config);

        Outcomes outcomes = new Outcomes();
        Instant from = mode == Mode.FAST_FORWARD ? start : Instant.now();
        long began = System.nanoTime();
        try (OutputFiles.Labels labels = new OutputFiles.Labels(labelFile)) {
            if (target != null) {
                overGrpc(traffic, labels, outcomes, dir, console);
            } else {
                ProfileSet profiles = population.profileSet(PROFILE_VERSION);
                RuleSet rules = StandardRules.compile(RULE_SET_VERSION);
                if (mode == Mode.REALTIME) {
                    inRealTime(traffic, rules, profiles, journal, labels, outcomes, dir, console);
                } else {
                    try (Sender sender =
                            new FastForwardSender(EngineConfig.defaults(), rules, profiles, start, journal)) {
                        send(traffic, sender, labels, outcomes, NOBODY);
                    }
                }
            }
        }
        double seconds = (System.nanoTime() - began) / 1e9;
        Files.writeString(runFile, describe(runId, from, outcomes), StandardOpenOption.CREATE_NEW);

        long requests = 0;
        long fraud = 0;
        for (Scenario scenario : Scenario.values()) {
            requests += outcomes.count(scenario);
            fraud += scenario.isFraud() ? outcomes.count(scenario) : 0;
        }
        console.printf(
                "%n%,d requests from %,d users, %.2f%% fraud, covering %s, took %.1f s (seed %d)%n%n",
                requests,
                users,
                100.0 * fraud / Math.max(1, requests),
                text(config.duration()),
                seconds,
                config.seed());
        console.print(outcomes.table());
        console.printf("%nfallbacks %,d, errors %,d%n", outcomes.fallbacks(), outcomes.errors());
        if (outcomes.unanswered() > 0) {
            console.printf("without an answer from Prahari %,d%n", outcomes.unanswered());
        }
        console.println("labels    " + labelFile);
        console.println("run file  " + runFile);
        if (target == null) {
            console.println("journal   " + journal);
        }
        return new Result(runId, dir, labelFile, runFile, outcomes);
    }

    /** Hears of every answer. */
    @FunctionalInterface
    private interface Observer {
        void answered(PlannedRequest planned, Answer answer);
    }

    private static final Observer NOBODY = (planned, answer) -> {};

    /** The only place where a request and its label are together: one goes left, the other right. */
    private static void send(
            Traffic traffic, Sender sender, OutputFiles.Labels labels, Outcomes outcomes, Observer observer)
            throws IOException {
        while (traffic.hasNext()) {
            PlannedRequest planned = traffic.next();
            Label label = planned.label();
            labels.write(planned.request().requestId(), label);
            var _ = sender.send(planned.offsetMicros(), planned.request()).whenComplete((answer, error) -> {
                outcomes.add(label.scenario(), answer);
                if (answer != null) {
                    observer.answered(planned, answer);
                }
            });
        }
    }

    private void overGrpc(Traffic traffic, OutputFiles.Labels labels, Outcomes outcomes, Path dir, PrintStream console)
            throws IOException, InterruptedException {
        try (PrahariClient prahari = new PrahariClient(target)) {
            prahari.requireServing(Duration.ofSeconds(5));
            PrahariClient.warmUp();
            OpenLoopSender sender = new OpenLoopSender(prahari);
            Thread progress = Thread.ofVirtual().start(() -> showProgress(outcomes, console));
            OutcomeSender feed = this.outcomes == null ? null : new OutcomeSender(this.outcomes);
            Observer observer = feed == null
                    ? NOBODY
                    : (planned, answer) -> feed.plan(
                            planned.request(),
                            Aftermath.of(
                                    config.seed(),
                                    planned.request(),
                                    planned.label().scenario(),
                                    answer.action(),
                                    reportDelay));
            try (feed;
                    sender) {
                send(traffic, sender, labels, outcomes, observer);
            } finally {
                progress.interrupt();
            }
            if (feed != null) {
                console.println(feed.summary());
            }
            reportLatency(sender, dir, console);
            console.printf("inside Prahari             %s%n", percentiles(prahari.serverLatency()));
        }
    }

    /** Every 5 seconds one line, so that a restart of Prahari can be watched. */
    private static void showProgress(Outcomes outcomes, PrintStream console) {
        try {
            for (int seconds = 5; ; seconds += 5) {
                Thread.sleep(Duration.ofSeconds(5));
                long answered = 0;
                for (Scenario scenario : Scenario.values()) {
                    answered += outcomes.count(scenario);
                }
                console.printf(
                        "%5d s  %,10d requests, %,d fallbacks, %,d without an answer from Prahari%n",
                        seconds, answered, outcomes.fallbacks(), outcomes.unanswered());
            }
        } catch (InterruptedException e) {
            // the run is over
        }
    }

    private static void inRealTime(
            Traffic traffic,
            RuleSet rules,
            ProfileSet profiles,
            Path journalDir,
            OutputFiles.Labels labels,
            Outcomes outcomes,
            Path dir,
            PrintStream console)
            throws Exception {
        EngineConfig config = EngineConfig.defaults();
        MonotonicClock clock = new MonotonicClock(0);
        long bootId = clock.nowMicros();
        DecisionEngine engine = new DecisionEngine(config, rules, profiles, new Sequencer(clock, 0), FaultHooks.NONE);
        OpenLoopSender sender = new OpenLoopSender(request -> Answer.of(engine.decide(request)));
        // Closed in this order: first no more calls, then no more records, then the last sync.
        try (JournalWriter journal = new JournalWriter(
                        engine.journal(),
                        JournalConfig.in(journalDir),
                        config.shardCount(),
                        bootId,
                        JournalListener.NONE);
                engine;
                sender) {
            engine.start();
            journal.start(bootId);
            send(traffic, sender, labels, outcomes, NOBODY);
        }
        reportLatency(sender, dir, console);
    }

    private static void reportLatency(OpenLoopSender sender, Path dir, PrintStream console) throws IOException {
        try (PrintStream file = new PrintStream(dir.resolve("latency.hlog").toFile())) {
            HistogramLogWriter log = new HistogramLogWriter(file);
            log.outputLogFormatVersion();
            log.outputLegend();
            log.outputIntervalHistogram(sender.latency());
        }
        console.printf("%nlatency from planned time  %s%n", percentiles(sender.latency()));
        console.printf("sender lag                 %s%n", percentiles(sender.lag()));
        if (sender.lag().getValueAtPercentile(99.9) > OpenLoopSender.MAX_LAG_NANOS) {
            console.println("The sender was more than 1 ms late at p99.9, so these latencies are NOT valid.");
        }
    }

    private static String percentiles(Histogram nanos) {
        return "p50 %,.0f µs   p99 %,.0f µs   p99.9 %,.0f µs   max %,.0f µs"
                .formatted(
                        nanos.getValueAtPercentile(50) / 1e3,
                        nanos.getValueAtPercentile(99) / 1e3,
                        nanos.getValueAtPercentile(99.9) / 1e3,
                        nanos.getMaxValue() / 1e3);
    }

    /** The run file (10 §10.2). Every value is a number or plain text, so nothing needs escaping. */
    private String describe(String runId, Instant from, Outcomes outcomes) {
        String commit = git("rev-parse", "--short", "HEAD");
        String mix = config.mix().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(e -> "\"" + e.getKey().mixKey() + "\": " + e.getValue())
                .collect(Collectors.joining(", "));
        StringBuilder byScenario = new StringBuilder();
        long honest = 0;
        long fraud = 0;
        for (Scenario scenario : Scenario.values()) {
            long count = outcomes.count(scenario);
            if (scenario.isFraud()) {
                fraud += count;
            } else {
                honest += count;
            }
            byScenario
                    .append(byScenario.isEmpty() ? "" : ", ")
                    .append('"')
                    .append(scenario)
                    .append("\": ")
                    .append(count);
        }
        return """
                {
                  "runId": "%s",
                  "simulatorCommit": "%s",
                  "workingTreeDirty": %b,
                  "seed": %d,
                  "mode": "%s",
                  "target": %s,
                  "config": { "rate": %s, "duration": "%s", "users": %d,
                              "mix": { %s },
                              "newPhonePercentPerDay": %s, "salaryDay": %d, "festivalDay": %d },
                  "simulatedStart": "%s",
                  "simulatedEnd": "%s",
                  "ruleSetVersionAtStart": %d,
                  "profileVersion": %d,
                  "counts": { "requests": %d, "honest": %d, "fraud": %d, "unanswered": %d, "errors": %d,
                              "byScenario": { %s } }
                }
                """.formatted(
                        runId,
                        commit.isEmpty() ? "unknown" : commit,
                        !git("status", "--porcelain").isEmpty(),
                        config.seed(),
                        mode.cliName(),
                        target == null ? "null" : "\"" + target + "\"",
                        config.rate() == TrafficConfig.NATURAL ? "\"natural\"" : config.rate(),
                        text(config.duration()),
                        users,
                        mix,
                        config.newPhonePercentPerDay(),
                        config.salaryDay(),
                        config.festivalDay(),
                        from.truncatedTo(ChronoUnit.SECONDS),
                        from.plus(config.duration()).truncatedTo(ChronoUnit.SECONDS),
                        outcomes.firstRuleSetVersion(),
                        outcomes.firstProfileVersion(),
                        honest + fraud + outcomes.errors(),
                        honest,
                        fraud,
                        outcomes.unanswered(),
                        outcomes.errors(),
                        byScenario);
    }

    /** Output of a git command, or empty if there is no git or no repository here. */
    private static String git(String... command) {
        try {
            String[] all = new String[command.length + 1];
            all[0] = "git";
            System.arraycopy(command, 0, all, 1, command.length);
            Process process = new ProcessBuilder(all)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return process.waitFor() == 0 ? output.strip() : "";
        } catch (IOException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    /** 90 minutes as {@code 1h30m}. */
    private static String text(Duration duration) {
        return duration.toString().substring(2).toLowerCase(Locale.ROOT);
    }
}
