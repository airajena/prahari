package io.github.airajena.prahari.core.replay;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.replay.Simulation.Fault;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * TS-04: with real threads and real races, replaying the journal gives exactly the decisions and the
 * counter values the live engine had. This is the project's main claim.
 */
class DeterminismTest {

    private static final int REQUESTS = 2_000;

    @TempDir
    Path dir;

    @Test
    void replayAgreesWithTheLiveEngineAndGlobalOrderDoesNot() throws Exception {
        int seeds = Integer.getInteger("prahari.determinism.seeds", 200);
        long first = Simulate.randomSeed();
        long decisions = 0;
        long values = 0;
        long wrongInGlobalOrder = 0;
        int seedsWrongInGlobalOrder = 0;
        for (int i = 0; i < seeds; i++) {
            Path run = dir.resolve("run");
            ThreadedRun.Result result = ThreadedRun.run(first + i, REQUESTS, Set.of(), run);
            assertThat(result.check().isComplete())
                    .as("seed 0x%X, %d shards, %d threads: %s", first + i, result.shards(), result.threads(), result)
                    .isTrue();
            assertThat(result.check().decisions()).isEqualTo(REQUESTS);
            decisions += result.check().decisions();
            values += result.check().counterValues();
            long wrong = ReplayCheck.globalOrderMismatches(run, result.rules().getFirst());
            wrongInGlobalOrder += wrong;
            seedsWrongInGlobalOrder += wrong > 0 ? 1 : 0;
            Simulate.deleteAll(run);
        }
        // The negative control: without it, a test that never reorders anything would pass as well.
        assertThat(seedsWrongInGlobalOrder)
                .as("seeds where global order gives other values")
                .isGreaterThan(seeds / 2);
        System.out.printf("""
                determinism: %d seeds from 0x%X, %,d decisions replayed, 0 mismatches
                  in shard order:  %,d counter values, 0 mismatches
                  in global order: %,d mismatches, in %d of %d seeds
                """, seeds, first, decisions, values, wrongInGlobalOrder, seedsWrongInGlobalOrder, seeds);
    }

    @Test
    void lateRepliesDoNotBreakReplay() throws Exception {
        assertExact(Set.of(Fault.SLOW_SHARD));
    }

    @Test
    void requestsRefusedHalfWayDoNotBreakReplay() throws Exception {
        assertExact(Set.of(Fault.FULL_QUEUE));
    }

    @Test
    void publishesDoNotBreakReplay() throws Exception {
        assertExact(EnumSet.of(Fault.RULE_PUBLISH, Fault.PROFILE_RELOAD));
    }

    private void assertExact(Set<Fault> faults) throws Exception {
        for (int i = 0; i < 10; i++) {
            long seed = Simulate.randomSeed();
            Path run = dir.resolve("run" + i);
            ThreadedRun.Result result = ThreadedRun.run(seed, REQUESTS, faults, run);
            assertThat(result.check().isComplete())
                    .as("seed 0x%X: %s", seed, result)
                    .isTrue();
            assertThat(ReplayCheck.run(run, new RuleSetHistory(result.rules())))
                    .as("a second recompute of seed 0x%X", seed)
                    .isEqualTo(result.check());
        }
    }
}
