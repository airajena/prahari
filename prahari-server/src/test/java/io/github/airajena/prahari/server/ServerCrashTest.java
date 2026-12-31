package io.github.airajena.prahari.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.journal.DiskProbe;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.replay.CounterReplay;
import io.github.airajena.prahari.core.replay.ReplayCheck;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.sim.RuleImport;
import io.github.airajena.prahari.sim.loadgen.Answer;
import io.github.airajena.prahari.sim.loadgen.OpenLoopSender;
import io.github.airajena.prahari.sim.loadgen.PrahariClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real server processes that die (08 TS-08 part 2, FM-SHD-1). Run {@code ./gradlew :prahari-server:test
 * --tests '*ServerCrash*' -Dprahari.crash.runs=20} for the full version.
 */
@Timeout(900)
class ServerCrashTest {

    /**
     * Loss allowed here, plus the slowest flush of the disk during the run. The target is 10 ms, and on a computer of
     * one's own this test prints less than that. But shared CI machines also pause.
     */
    private static final long ALLOWED_LOSS_NANOS = 500_000_000;

    private static final int PER_SECOND = 2_000;

    @TempDir
    Path temp;

    private final TestDatabase database = new TestDatabase();

    private static DecisionRequest payment(String id, int n) {
        String user = "u" + n % 50;
        return new DecisionRequest(
                id, Checkpoint.PAYMENT, user, "d" + user, "p" + n % 7, 100 + n % 900, "", n % 9 == 0, false);
    }

    private Map<String, JournaledDecision> journal() throws IOException {
        Map<String, JournaledDecision> written = new HashMap<>();
        new JournalReader(temp.resolve("data").resolve("journal"))
                .read((JournaledDecision d) -> assertThat(
                                written.put(d.request().requestId(), d))
                        .as("written once")
                        .isNull());
        return written;
    }

    @Test
    void afterAHardKillEverythingButTheLastMomentIsBack() throws Exception {
        int runs = Integer.getInteger("prahari.crash.runs", 1);
        Random random = new Random();
        Path data = temp.resolve("data");
        List<Long> losses = new ArrayList<>();
        Map<String, Answer> lastRun = Map.of();
        int answered = 0;
        for (int run = 0; run <= runs; run++) {
            try (ServerProcess server = ServerProcess.start(
                            PrahariServer.class,
                            List.of("-Xmx512m"),
                            database,
                            data,
                            temp.resolve("server.log").toFile(),
                            "--prahari.warm-up-requests=2000",
                            "--prahari.snapshot-interval=200ms");
                    PrahariClient prahari = new PrahariClient(server.target())) {
                if (run == 0) {
                    assertThat(RuleImport.publish(server.admin(), TestServer.KEY))
                            .isPositive();
                }
                // What was answered before the kill and reached the journal gets the same answer again.
                Map<String, JournaledDecision> before = journal();
                int n = 0;
                for (Map.Entry<String, Answer> old : lastRun.entrySet()) {
                    if (before.containsKey(old.getKey())
                            && old.getValue().source() != Answer.Source.CLIENT_FALLBACK
                            && n++ < 500) {
                        int number = Integer.parseInt(
                                old.getKey().substring(old.getKey().indexOf('-') + 1));
                        assertThat(prahari.apply(payment(old.getKey(), number))).isEqualTo(old.getValue());
                    }
                }

                Map<String, Long> answeredAt = new ConcurrentHashMap<>();
                Map<String, Answer> answers = new ConcurrentHashMap<>();
                OpenLoopSender sender = new OpenLoopSender(prahari);
                DiskProbe disk = new DiskProbe(temp.resolve("probe"));
                // Every other server dies right after its start.
                int millis = run % 2 == 0 ? 1_500 + random.nextInt(1_000) : 20 + random.nextInt(100);
                int count = PER_SECOND * millis / 1_000;
                for (int i = 0; i < count; i++) {
                    String id = run + "-" + i;
                    var _ = sender.send(i * 1_000_000L / PER_SECOND, payment(id, i))
                            .thenAccept(answer -> {
                                answeredAt.put(id, System.nanoTime());
                                answers.put(id, answer);
                            });
                }
                long killedAt = System.nanoTime();
                server.kill(); // some requests are still under way
                sender.close();
                long slowestFlush = disk.stopAndGetSlowestNanos();

                Map<String, JournaledDecision> written = journal();
                long worst = 0;
                for (Map.Entry<String, Answer> answer : answers.entrySet()) {
                    if (answer.getValue().source() != Answer.Source.CLIENT_FALLBACK
                            && !written.containsKey(answer.getKey())) {
                        worst = Math.max(worst, killedAt - answeredAt.get(answer.getKey()));
                    }
                }
                assertThat(worst)
                        .as("oldest lost answer, ns before the kill; the slowest flush took %d ns", slowestFlush)
                        .isLessThan(ALLOWED_LOSS_NANOS + slowestFlush);
                losses.add(worst);
                answered += answers.size();
                lastRun = answers;
            }
        }
        // Each run started from the counters it recovered. So if all its decisions replay exactly, those
        // counters were what the run before had made durable (FR-44).
        ReplayCheck.Report replay = ReplayCheck.run(data.resolve("journal"), publishedRuleSets(data));
        assertThat(replay.matches()).as(replay.toString()).isTrue();
        assertThat(replay.unknownRuleSets()).isZero();
        assertThat(replay.gaps()).noneMatch(g -> g.cause() == CounterReplay.GapCause.DAMAGE);
        assertThat(replay.counterValues()).isGreaterThan(replay.decisions());
        losses.sort(null);
        System.out.printf(
                "server crash test: %d kills, %d answers; oldest lost answer before the kill: median %d µs, max %d µs%n",
                losses.size(), answered, losses.get(losses.size() / 2) / 1_000, losses.getLast() / 1_000);
    }

    /** Only a server knows them, so this starts one more. */
    private RuleSetHistory publishedRuleSets(Path data) {
        try (TestServer server = TestServer.start(database, data)) {
            assertThat(server.send("GET", "/actuator/prometheus", null, null)
                            .raw()
                            .body())
                    .as("this start continued from snapshots")
                    .contains("prahari_recovery_snapshots "
                            + server.engine().shards().size() + ".0");
            RuleSet newest = server.engine().ruleSet();
            assertThat(newest.version()).isEqualTo(2);
            return RuleSetHistory.of(newest);
        }
    }

    @Test
    void aDeadShardEndsTheProcessAndARestartHasTheCounters() throws Exception {
        Path data = temp.resolve("data");
        Path killSwitch = temp.resolve("kill");
        try (ServerProcess server = ServerProcess.start(
                        FaultyServer.class,
                        List.of("-Dfaulty.killShardWhenExists=" + killSwitch),
                        database,
                        data,
                        temp.resolve("server.log").toFile(),
                        "--prahari.warm-up-requests=2000");
                PrahariClient prahari = new PrahariClient(server.target())) {
            RuleImport.publish(server.admin(), TestServer.KEY);
            for (int i = 0; i < 4; i++) {
                assertThat(prahari.apply(card("before" + i)).reasons()).isEmpty();
            }
            Files.createFile(killSwitch);
            Answer dying = prahari.apply(card("dying"));
            assertThat(dying.source()).isIn(Answer.Source.FALLBACK, Answer.Source.CLIENT_FALLBACK);
            assertThat(server.awaitExit())
                    .as("so that whatever runs it starts it again")
                    .isEqualTo(1);
        }
        assertThat(Files.readString(temp.resolve("server.log")))
                .contains("engine_died", "StackOverflowError: asked for by the test");
        assertThat(journal()).as("records were finished before the end").containsKeys("before0", "before3", "dying");

        try (TestServer server = TestServer.start(database, data);
                PrahariClient prahari = new PrahariClient(server.target())) {
            // The event of the dead shard is lost, so this is the fifth or the sixth attempt of the minute.
            prahari.apply(card("after0"));
            prahari.apply(card("after1"));
            assertThat(prahari.apply(card("after2")).reasons()).contains("CARD_TEST_TINY_BURST_USER");
        }
    }

    /** A tiny payment. The rule blocks it after five attempts in a minute. */
    private static DecisionRequest card(String id) {
        return new DecisionRequest(id, Checkpoint.PAYMENT, "U1", "D1", "P1", 100, "", false, false);
    }
}
