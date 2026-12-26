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
