package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.journal.JournaledOutcome;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Kills servers while they read outcomes (08 TS-17d). Kafka may give an outcome twice, but it must count once. Run
 * with {@code -Dprahari.crash.runs=20} for the full version.
 */
@Timeout(900)
class OutcomeCrashTest {

    private static final int USERS = 40;
    private static final int PER_USER = 250;

    @TempDir
    Path temp;

    @Test
    void everyOutcomeCountsExactlyOnce() throws Exception {
        TestDatabase database = new TestDatabase();
        Path data = temp.resolve("data");
        Random random = new Random();
        int kills = Integer.getInteger("prahari.crash.runs", 2);
        try (TestKafka kafka = new TestKafka()) {
            try (TestServer server = TestServer.start(database, data)) {
                server.rule("EXACTLY", "failed_count(user, 24h) == " + PER_USER, "CHALLENGE", "LIVE");
                server.publish();
            }
            Thread feed = Thread.ofPlatform().start(() -> {
                for (int i = 0; i < USERS * PER_USER; i++) {
                    String user = "U" + i % USERS;
                    kafka.send(user, """
                                    {"requestId":"r%d","outcome":"FAILED","eventTime":"%s","userId":"%s",\
                                    "payeeId":"P1","amountPaise":100}""".formatted(i, Instant.now(), user));
                    if (i % 100 == 0) {
                        java.util.concurrent.locks.LockSupport.parkNanos(20_000_000);
                    }
                }
            });
            for (int kill = 0; kill < kills; kill++) {
                try (ServerProcess server = start(database, data)) {
                    int before = OutcomeFeedTest.outcomes(data).size();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                    while (OutcomeFeedTest.outcomes(data).size() == before && System.nanoTime() < deadline) {
                        Thread.sleep(1);
                    }
                    Thread.sleep(random.nextInt(100));
                    server.kill();
                }
            }
            feed.join();
            kafka.flush();

            try (TestServer server = TestServer.start(database, data, TestKafka.setting())) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (OutcomeFeedTest.outcomes(data).size() < USERS * PER_USER && System.nanoTime() < deadline) {
                    Thread.sleep(100);
                }
                for (int user = 0; user < USERS; user++) {
                    assertThat(server.pay("check" + user, "U" + user, "P2", 100).reasons())
                            .as("outcomes of U" + user)
                            .containsExactly("EXACTLY");
                }
            }
            List<JournaledOutcome> written = OutcomeFeedTest.outcomes(data);
            Map<Integer, List<Long>> offsets = written.stream()
                    .collect(Collectors.groupingBy(
                            o -> o.outcome().partition(),
                            Collectors.mapping(o -> o.outcome().offset(), Collectors.toList())));
            assertThat(written).hasSize(USERS * PER_USER);
            offsets.values()
                    .forEach(its -> assertThat(its)
                            .as("in order, without holes")
                            .isEqualTo(LongStream.range(0, its.size()).boxed().toList()));
            assertThat(new TreeSet<>(offsets.keySet())).hasSize(TestKafka.PARTITIONS);
        }
    }

    private ServerProcess start(TestDatabase database, Path data) throws Exception {
        return ServerProcess.start(
                PrahariServer.class,
                List.of("-Xmx512m"),
                database,
                data,
                temp.resolve("server.log").toFile(),
                "--prahari.snapshot-interval=50ms",
                TestKafka.setting());
    }
}
