package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.sim.RuleImport;
import io.github.airajena.prahari.sim.SimulatorCli;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Nobody waits longer than the time limit while shards stop now and then (08 TS-07, NFR-3). The server and
 * the simulator are processes of their own: a test JVM is too slow to send this much.
 *
 * <p>On every build the shards stop for up to a second and answers may be a little late, because shared CI
 * machines are. The strict version allows 1 in 10,000 answers to be more than 1 ms late, and only looks at what comes after the first 5 seconds,
 * because the warm-up does not know the code that stops the shards: {@code ./gradlew :prahari-server:test --tests
 * '*DeadlineLoad*' -Dprahari.deadline.seconds=60}.
 */
@Timeout(900)
class DeadlineLoadTest {

    private static final long LIMIT_MICROS = 20_000;
    private static final int SKIPPED_SECONDS = 5;

    @TempDir
    Path temp;

    @Test
    void answersComeInTimeWhileShardsStop() throws Exception {
        Integer strictSeconds = Integer.getInteger("prahari.deadline.seconds");
        boolean strict = strictSeconds != null;
        int perSecond = strict ? 5_000 : 1_000;
        int seconds = strict ? SKIPPED_SECONDS + strictSeconds : 4;
        int count = perSecond * (strict ? strictSeconds : seconds);
        List<String> javaOptions = List.of(
                "-Xmx1g",
                "-XX:+UseZGC",
                // The short version has about 12,000 shard messages, so about 12 stops. With 3 or 4, some runs had
                // none.
                "-Dfaulty.slowInMillion=" + (strict ? 500 : 1_000),
                "-Dfaulty.longestMillis=" + (strict ? 40 : 300));
        Path log = temp.resolve("server.log");
        Path data = temp.resolve("data");
        try (ServerProcess server = ServerProcess.start(
                FaultyServer.class,
                javaOptions,
                new TestDatabase(),
                data,
                log.toFile(),
                "--prahari.warm-up-requests=" + (strict ? 20_000 : 2_000))) {
            RuleImport.publish(server.admin(), TestServer.KEY);
            simulate(server.target(), perSecond, seconds);
            Thread.sleep(2_000); // the last late shards, then the last records
        }

        int[] by = new int[Fallback.values().length];
        List<Long> micros = new ArrayList<>();
        AtomicLong from = new AtomicLong();
        new JournalReader(data.resolve("journal")).read((JournaledDecision d) -> {
            from.compareAndSet(0, d.receiveMicros() + (strict ? SKIPPED_SECONDS * 1_000_000L : 0));
            if (d.receiveMicros() < from.get()) {
                return;
            }
            by[d.fallback().ordinal()]++;
            micros.add(d.latencyMicros());
        });
        micros.sort(null);
        long worst = micros.getLast();
        long late = micros.stream().filter(m -> m > LIMIT_MICROS + 1_000).count();
        System.out.printf(
                "deadline load test: %d requests, %d timeouts, %d overloads; p99.9 %d µs, max %d µs, %d later than"
                        + " 21 ms%n",
                micros.size(),
                by[Fallback.FALLBACK_TIMEOUT.ordinal()],
                by[Fallback.FALLBACK_OVERLOAD.ordinal()],
                micros.get((int) (micros.size() * 0.999)),
                worst,
                late);
        assertThat(micros).as("decisions").hasSizeGreaterThan(count / 2);
        assertThat(by[Fallback.NONE.ordinal()]).as("normal decisions").isPositive();
        assertThat(by[Fallback.FALLBACK_TIMEOUT.ordinal()]).as("fallbacks").isPositive();
        if (strict) {
            assertThat(late).as("answers later than 21 ms").isLessThanOrEqualTo(micros.size() / 10_000);
        } else {
            assertThat(worst).as("µs until the decision").isLessThanOrEqualTo(LIMIT_MICROS + 250_000);
        }
        assertThat(Files.readString(log)).doesNotContain("ERROR");
    }

    private void simulate(String target, int perSecond, int seconds) throws Exception {
        Path log = temp.resolve("simulator.log");
        ProcessBuilder simulator = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-Xmx1g",
                        "-Dstdout.encoding=UTF-8",
                        "-XX:+UseZGC",
                        SimulatorCli.class.getName(),
                        "run",
                        "--seed",
                        "42",
                        "--users",
                        "5000",
                        "--rate",
                        Integer.toString(perSecond),
                        "--duration",
                        seconds + "s",
                        "--target",
                        target,
                        "--out",
                        temp.resolve("run").toString(),
                        "--labels-dir",
                        temp.resolve("labels").toString())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        simulator.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        Process process = simulator.start();
        try {
            assertThat(process.waitFor(seconds + 60L, TimeUnit.SECONDS)).isTrue();
        } finally {
            process.destroyForcibly().onExit().join();
        }
        assertThat(process.exitValue()).as(Files.readString(log)).isZero();
    }
}
