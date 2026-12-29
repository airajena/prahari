package io.github.airajena.prahari.core.backtest;

import io.github.airajena.prahari.core.counter.CounterSpec;
import java.util.List;

/**
 * What a back-test found.
 *
 * @param mode {@code FACTS} if every fact came from the journal
 * @param requests decisions in the range, those without a rule result included
 * @param fallbacks decisions in the range that live rules never saw. They are in no other number
 * @param labelled whether the numbers per scenario are filled in
 * @param rules one per candidate, in the order they were given
 * @param together all candidates as if they were one rule: each request counts once
 */
public record BacktestResult(
        Mode mode,
        long requests,
        long fallbacks,
        boolean labelled,
        List<Outcome> rules,
        Outcome together,
        List<Warning> warnings) {

    public enum Mode {
        /** Rules ran on the facts that the live engine recorded. */
        FACTS,
        /** At least one counter had to be built from the events, because it was not recorded. */
        RECOMPUTE
    }

    /** Something the reader of the numbers must know. */
    public record Warning(String code, String message) {}

    /**
     * What one rule would have done.
     *
     * @param evaluated requests at the rule's checkpoint
     * @param errors requests on which the rule failed, for example by dividing by zero
     * @param scenarios empty without labels
     * @param counters what the rule read
     * @param sampleRequestIds a few of the matched requests, the first ones
     */
    public record Outcome(
            long evaluated,
            long matched,
            long errors,
            long matchedAmountPaise,
            List<ScenarioCount> scenarios,
            List<CounterSource> counters,
            List<String> sampleRequestIds) {

        public long matched(boolean fraud) {
            return scenarios.stream()
                    .filter(s -> s.fraud() == fraud)
                    .mapToLong(ScenarioCount::matched)
                    .sum();
        }

        /** Labelled requests at the rule's checkpoint. */
        public long total(boolean fraud) {
            return scenarios.stream()
                    .filter(s -> s.fraud() == fraud)
                    .mapToLong(ScenarioCount::requests)
                    .sum();
        }
    }

    /**
     * @param requests how many requests of this scenario the rule looked at
     * @param incidents fraud incidents with at least one such request
     * @param incidentsCaught incidents in which the rule matched at least one request
     */
    public record ScenarioCount(
            String scenario, boolean fraud, long requests, long matched, long incidents, long incidentsCaught) {}

    /** @param live {@code true} if its values are those that the live decisions saw */
    public record CounterSource(CounterSpec counter, boolean live) {}
}
