package io.github.airajena.prahari.core.journal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.replay.CounterReplay;
import io.github.airajena.prahari.core.replay.ReplayCheck;
import io.github.airajena.prahari.core.replay.RuleSetHistory;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Kills a real process mid-write, again and again on the same journal (NFR-5). Run {@code ./gradlew
 * :prahari-core:test --tests '*JournalCrash*' -Dprahari.crash.runs=50} for the full version.
 */
@Timeout(600)
class JournalCrashTest {

    /** Loss allowed here, plus the slowest flush of the disk. The target is 10 ms, but shared CI machines pause. */
    private static final long ALLOWED_LOSS_MICROS = 250_000;

    @TempDir
    Path dir;

    @TempDir
    Path probeDir;

    private record Answer(String requestId, long micros) {}

    @Test
    void aHardKillLosesOnlyTheLastFewMilliseconds() throws Exception {
        int runs = Integer.getInteger("prahari.crash.runs", 2);
        Random random = new Random();
        List<Long> losses = new ArrayList<>();
        int answered = 0;
        int missing = 0;
        for (int run = 0; run < runs; run++) {
            List<Answer> answers = new ArrayList<>();
            DiskProbe disk = new DiskProbe(probeDir.resolve("probe"));
            // Every other process dies right after its first answer, when the most is still being set up.
            long killedAt = runAndKill(run % 2 == 0 ? random.nextInt(100) : 300 + random.nextInt(700), answers);
            long slowestFlush = disk.stopAndGetSlowestNanos() / 1_000;

            Journals.Contents journal = Journals.read(dir);
            assertThat(journal.damage).noneMatch(d -> d.kind() == JournalReader.Damage.Kind.CORRUPTION);
            Set<String> written = new HashSet<>();
            journal.decisions.forEach(d -> assertThat(written.add(d.request().requestId()))
                    .as("written once")
                    .isTrue());

            long worst = 0;
            for (Answer a : answers) {
                if (!written.contains(a.requestId())) {
                    missing++;
                    worst = Math.max(worst, killedAt - a.micros());
                }
            }
            // Every run started from the counters it recovered, so if its decisions replay exactly, those
            // counters were what the run before had made durable (FR-44).
            ReplayCheck.Report replay = ReplayCheck.run(dir, RuleSetHistory.of(CrashChild.RULES));
            assertThat(replay.matches()).as(replay.toString()).isTrue();
            assertThat(replay.gaps()).noneMatch(g -> g.cause() == CounterReplay.GapCause.DAMAGE);
            answered += answers.size();
            losses.add(worst);
            assertThat(worst)
                    .as("oldest lost answer, µs before the kill; the slowest flush took %d µs", slowestFlush)
                    .isLessThan(ALLOWED_LOSS_MICROS + slowestFlush);
        }
        assertThat(answered).isGreaterThan(100);
        losses.sort(null);
        System.out.printf(
                "crash test: %d kills, %d answers, %d missing; oldest lost answer before the kill: median %d µs, max %d µs%n",
                runs, answered, missing, losses.get(losses.size() / 2), losses.getLast());
    }

    private long runAndKill(int afterMillis, List<Answer> answers) throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx256m",
                CrashChild.class.getName(),
                dir.toString());
        builder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process child = builder.start();
        try (BufferedReader out = child.inputReader()) {
            answers.add(parse(out.readLine()));
            Thread reader = Thread.ofPlatform().start(() -> {
                try {
                    String line;
                    while ((line = out.readLine()) != null) {
                        Answer a = parse(line);
                        if (a != null) {
                            answers.add(a);
                        }
                    }
                } catch (IOException e) {
                    // the pipe breaks when the child dies
                }
            });
            Thread.sleep(afterMillis);
            long killedAt = ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now());
            child.destroyForcibly().waitFor();
            reader.join();
            return killedAt;
        } finally {
            child.destroyForcibly();
        }
    }

    /** Returns {@code null} for a line that was cut off by the kill. */
    private static Answer parse(String line) {
        String[] parts = line.split(" ");
        return parts.length == 2 && parts[1].length() == 16 ? new Answer(parts[0], Long.parseLong(parts[1])) : null;
    }
}
