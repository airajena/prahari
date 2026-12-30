package io.github.airajena.prahari.core.replay;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.backtest.Backtest;
import io.github.airajena.prahari.core.backtest.BacktestResult;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.profile.Blocklist;
import io.github.airajena.prahari.core.replay.Simulation.Fault;
import io.github.airajena.prahari.core.rule.CompiledRule;
import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleSet;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A back-test of a rule that was live must find exactly the requests it matched live (FR-42), although real
 * threads mixed up the order in which the shards counted them.
 */
class BacktestVersusLiveTest {

    @TempDir
    Path dir;

    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4})
    void aRuleThatWasLiveMatchesWhatItMatchedLive(long seed) throws Exception {
        Set<Fault> faults = Set.of(Fault.SLOW_SHARD, Fault.DUPLICATE_REQUEST, Fault.PROFILE_RELOAD);
        List<RuleSet> published = ThreadedRun.run(seed, 6_000, faults, dir).rules();
        assertThat(published).hasSize(1);
        RuleSet live = published.getFirst();

        List<JournaledDecision> decisions = new ArrayList<>();
        new JournalReader(dir).read((JournaledDecision d) -> decisions.add(d));
        List<Long> times = decisions.stream()
                .map(JournaledDecision::receiveMicros)
                .sorted()
                .toList();
        compare(live, decisions, times.getFirst(), times.getLast() + 1);
        compare(live, decisions, times.get(times.size() / 3), times.get(times.size() * 3 / 4));
    }

    private void compare(RuleSet live, List<JournaledDecision> decisions, long from, long to) throws Exception {
        List<RuleDefinition> rules = Stream.of(Checkpoint.values())
                .flatMap(checkpoint -> live.rules(checkpoint).stream())
                .map(CompiledRule::definition)
                .toList();
        BacktestResult result = Backtest.run(
                new Backtest.Request(
                        dir,
                        at(from),
                        at(to),
                        Backtest.candidates(rules),
                        true,
                        RuleSetHistory.of(live),
                        SimRules::profiles,
                        new Blocklist(),
                        null,
                        1L << 30),
                (read, percent) -> {});

        List<JournaledDecision> inRange = decisions.stream()
                .filter(d -> d.receiveMicros() >= from && d.receiveMicros() < to)
                .toList();
        assertThat(result.requests()).isEqualTo(inRange.size()).isPositive();
        long matches = 0;
        for (int i = 0; i < rules.size(); i++) {
            int position = live.positionOf(rules.get(i).id());
            List<JournaledDecision> matched = inRange.stream()
                    .filter(d -> d.fallback() == Fallback.NONE)
                    .filter(d ->
                            d.reasons().contains(position) || d.shadowMatches().contains(position))
                    .toList();
            matches += matched.size();
            assertThat(result.rules().get(i).matched())
                    .as(rules.get(i).toString())
                    .isEqualTo(matched.size());
            assertThat(matched)
                    .extracting(d -> d.request().requestId())
                    .containsAll(result.rules().get(i).sampleRequestIds());
        }
        assertThat(matches).as("the rules must do something").isPositive();
    }

    private static Instant at(long micros) {
        return Instant.EPOCH.plus(micros, ChronoUnit.MICROS);
    }
}
