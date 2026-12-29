package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.sim.RuleImport;
import io.github.airajena.prahari.sim.SimulatorCli;
import io.github.airajena.prahari.sim.StandardRules;
import io.github.airajena.prahari.sim.loadgen.FastForwardSender;
import io.github.airajena.prahari.sim.traffic.PlannedRequest;
import io.github.airajena.prahari.sim.traffic.Population;
import io.github.airajena.prahari.sim.traffic.Traffic;
import io.github.airajena.prahari.sim.traffic.TrafficConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/**
 * How much slower live decisions get while back-tests run (FR-43, 09 §7). Runs without and with a back-test
 * take turns, so that whatever else the computer does hits both. Needs a quiet computer, so not on every
 * build: {@code ./gradlew :prahari-server:test --tests '*BacktestLoad*' -Dprahari.backtest.rate=1000}.
 */
@Timeout(900)
@EnabledIfSystemProperty(named = "prahari.backtest.rate", matches = "\\d+")
class BacktestLoadTest {

    private static final int ROUNDS = 4;
    private static final int SECONDS = 12;
    private static final int SKIPPED_SECONDS = 3;

    @TempDir
    Path temp;

    private record Phase(boolean backtest, long fromMicros, long toMicros, String endToEnd) {}

    @Test
    void liveDecisionsStayFastWhileABacktestRuns() throws Exception {
        int perSecond = Integer.getInteger("prahari.backtest.rate");
        TestDatabase database = new TestDatabase();
        Path data = temp.resolve("data");
        try (TestServer server = TestServer.start(database, data)) {
            RuleImport.publish(server.uri(), TestServer.KEY);
            assertThat(server.engine().ruleSet().version()).isEqualTo(2);
        }
        writeOneDay(data.resolve("journal"));

        List<Phase> phases = new ArrayList<>();
        Path log = temp.resolve("server.log");
        try (ServerProcess process = ServerProcess.start(
                PrahariServer.class,
                List.of("-Xmx2g", "-XX:+UseZGC"),
                database,
                data,
                log.toFile(),
                "--prahari.warm-up-requests=20000")) {
            TestServer server = TestServer.at(process.admin().getPort());
            simulate(process.target(), perSecond, 5, "warm-up");
            for (int i = 0; i < 2 * ROUNDS; i++) {
                boolean backtest = i % 2 == 1;
                if (backtest) {
                    for (int job = 0; job < 10; job++) {
                        startJob(server);
                    }
                }
                long from = nowMicros();
                String line = simulate(process.target(), perSecond, SECONDS, "run-" + i);
                phases.add(new Phase(backtest, from, nowMicros(), line));
                if (backtest) {
                    assertThat(database.value("SELECT count(*) FROM backtest_jobs WHERE status = 'QUEUED'"))
                            .as("back-tests must last until the end of the run")
                            .isNotEqualTo("0");
                    database.run(
                            "UPDATE backtest_jobs SET status = 'CANCELLED'" + " WHERE status IN ('QUEUED', 'RUNNING')");
                    Thread.sleep(1_500);
                }
            }
        }
        report(perSecond, data, phases);
        Files.readString(log)
                .lines()
                .filter(line -> line.contains("backtest_finished"))
                .forEach(System.out::println);
        assertThat(Files.readString(log)).doesNotContain("ERROR");
    }

    /** History for the back-tests, as if this server had run since yesterday. */
    private static void writeOneDay(Path journal) throws Exception {
        Population population = new Population(42, 100_000);
        Traffic traffic = new Traffic(population, TrafficConfig.of(42, TrafficConfig.NATURAL, Duration.ofHours(22)));
        Instant start = Instant.now().minus(Duration.ofHours(23));
        ProfileSet profiles = population.profileSet(0);
        try (FastForwardSender sender =
                new FastForwardSender(EngineConfig.defaults(), StandardRules.compile(2), profiles, start, journal)) {
            while (traffic.hasNext()) {
                PlannedRequest planned = traffic.next();
                sender.send(planned.offsetMicros(), planned.request()).join();
            }
        }
    }

    private static void startJob(TestServer server) {
        Instant now = Instant.now();
        server.post("/api/v1/backtests", """
                {"from": "%s", "to": "%s", "rules": [{"inline": {"id": "MULE_24H", "checkpoint": "PAYMENT",
                 "condition": "distinct_payers(payee, 24h) >= 10 && !profile.payee.is_merchant",
                 "action": "REVIEW"}}]}""".formatted(now.minus(Duration.ofHours(24)), now))
                .expect(202);
    }

    private static long nowMicros() {
        return ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now());
    }

    private void report(int perSecond, Path data, List<Phase> phases) throws Exception {
        List<List<Long>> micros = new ArrayList<>();
        List<Long> first = new ArrayList<>();
        phases.forEach(p -> {
            micros.add(new ArrayList<>());
            first.add(0L);
        });
        new JournalReader(data.resolve("journal"))
                .readRange(phases.getFirst().fromMicros(), Long.MAX_VALUE, (JournaledDecision d) -> {
                    for (int i = 0; i < phases.size(); i++) {
                        Phase phase = phases.get(i);
                        if (d.receiveMicros() >= phase.fromMicros() && d.receiveMicros() < phase.toMicros()) {
                            if (first.get(i) == 0) {
                                first.set(i, d.receiveMicros());
                            }
                            if (d.receiveMicros() - first.get(i) > SKIPPED_SECONDS * 1_000_000L) {
                                micros.get(i).add(d.latencyMicros());
                            }
                        }
                    }
                });
        System.out.printf("back-test load test, %d requests per second%n", perSecond);
        for (int i = 0; i < phases.size(); i++) {
            List<Long> sorted = micros.get(i).stream().sorted().toList();
            assertThat(sorted).hasSizeGreaterThan(perSecond);
            System.out.printf(
                    "%-9s inside Prahari: p50 %d µs, p99 %d µs, p99.9 %d µs, max %d µs | end to end: %s%n",
                    phases.get(i).backtest() ? "back-test" : "alone",
                    at(sorted, 0.5),
                    at(sorted, 0.99),
                    at(sorted, 0.999),
                    sorted.getLast(),
                    phases.get(i).endToEnd());
        }
    }

    private static long at(List<Long> sorted, double share) {
        return sorted.get((int) (sorted.size() * share));
    }

    /** Returns the simulator's line about latency. */
    private String simulate(String target, int perSecond, int seconds, String name) throws Exception {
        Path log = temp.resolve(name + ".log");
        ProcessBuilder simulator = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-Xmx1g",
                        "-Dstdout.encoding=UTF-8",
                        "-XX:+UseZGC",
                        SimulatorCli.class.getName(),
                        "run",
                        "--seed",
                        Integer.toString(name.hashCode() & 0xFFFF),
                        "--users",
                        "20000",
                        "--rate",
                        Integer.toString(perSecond),
                        "--duration",
                        seconds + "s",
                        "--target",
                        target,
                        "--out",
                        temp.resolve(name).toString(),
                        "--labels-dir",
                        temp.resolve(name).toString())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        simulator.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        Process process = simulator.start();
        try {
            assertThat(process.waitFor(seconds + 60L, TimeUnit.SECONDS)).isTrue();
        } finally {
            process.destroyForcibly().onExit().join();
        }
        String output = Files.readString(log);
        assertThat(process.exitValue()).as(output).isZero();
        return output.lines()
                .filter(line -> line.startsWith("latency from planned time")
                        || line.contains("NOT valid")
                        || line.startsWith("fallbacks"))
                .map(line -> line.replace("latency from planned time", "").strip())
                .reduce("", (a, b) -> a + " " + b);
    }
}
