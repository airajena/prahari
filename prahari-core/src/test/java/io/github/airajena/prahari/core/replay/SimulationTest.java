package io.github.airajena.prahari.core.replay;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.replay.Simulate.Mode;
import io.github.airajena.prahari.core.replay.Simulation.Fault;
import java.io.IOException;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** TS-11: whole-engine runs with injected faults, checked against every invariant of 08 §5.2. */
class SimulationTest {

    @TempDir
    Path dir;

    @Test
    void newRandomSeedsHoldEveryInvariant() throws InterruptedException {
        int seeds = Integer.getInteger("prahari.sim.seeds", 100);
        long first = Simulate.randomSeed();
        List<Throwable> failures = Simulate.runMany(
                Mode.DETERMINISTIC, first, seeds, Simulate.REQUESTS, Simulate.workers(Mode.DETERMINISTIC));
        assertThat(failures).isEmpty();
        System.out.printf("simulation: %d seeds from 0x%X, all invariants held%n", seeds, first);
    }

    @Test
    void realThreadsWithFaultsHoldEveryInvariantToo() throws Exception {
        for (int i = 0; i < 5; i++) {
            Simulate.run(Mode.REAL_THREADS, Simulate.randomSeed(), Simulate.REQUESTS, EnumSet.allOf(Fault.class));
        }
    }

    /** Otherwise the runs would say nothing about snapshots. */
    @Test
    void theRunsReachTheRarePlaces() {
        long used = 0;
        long refused = 0;
        long outcomes = 0;
        long readAgain = 0;
        long backfills = 0;
        long histories = 0;
        for (int i = 1; i <= 20; i++) {
            // Seeds next to each other would begin with much the same random numbers.
            long seed = i * 0x9E3779B97F4A7C15L;
            Simulation.Stats run =
                    Simulation.run(seed, Simulate.REQUESTS, EnumSet.allOf(Fault.class), dir.resolve("run-" + i));
            used += run.snapshotRecoveries();
            refused += run.rejectedSnapshots();
            outcomes += run.outcomes();
            readAgain += run.outcomesReadAgain();
            backfills += run.backfills();
            histories += run.histories();
        }
        System.out.printf(
                "simulation: %d recoveries from snapshots, %d snapshots refused, %d outcomes, %d read again,"
                        + " %d backfills, %d histories added%n",
                used, refused, outcomes, readAgain, backfills, histories);
        assertThat(used).isGreaterThan(5);
        assertThat(refused).isGreaterThan(5);
        assertThat(outcomes).isGreaterThan(1_000);
        assertThat(readAgain)
                .as("outcomes that a crash took out of the journal")
                .isGreaterThan(5);
        assertThat(backfills).isGreaterThan(5);
        assertThat(histories).isGreaterThan(200);
    }

    @Test
    void theSameSeedGivesTheSameRun() {
        Simulation.Stats first =
                Simulation.run(0x5EED, Simulate.REQUESTS, EnumSet.allOf(Fault.class), dir.resolve("first"));
        Simulation.Stats second =
                Simulation.run(0x5EED, Simulate.REQUESTS, EnumSet.allOf(Fault.class), dir.resolve("second"));
        assertThat(second).isEqualTo(first);
    }

    /** Every seed that ever found a bug, so that the bug cannot come back. */
    @ParameterizedTest
    @MethodSource("regressionSeeds")
    void regressionSeed(String line) throws Exception {
        String[] parts = line.split("\\s+");
        Simulate.run(
                Mode.valueOf(parts[1]), Long.decode(parts[0]), Integer.parseInt(parts[2]), EnumSet.allOf(Fault.class));
    }

    static List<String> regressionSeeds() throws IOException {
        try (var in = SimulationTest.class.getResourceAsStream("/sim/regression-seeds.txt")) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                    .lines()
                    .filter(l -> !l.isBlank() && !l.startsWith("#"))
                    .toList();
        }
    }
}
