package io.github.airajena.prahari.sim;

import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.sim.loadgen.Answer;
import io.github.airajena.prahari.sim.traffic.Scenario;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;

/** Counts which scenario got which answer. Safe from any thread. */
final class Outcomes {

    private static final int ACTIONS = DecisionAction.values().length;

    private final AtomicLongArray counts = new AtomicLongArray(Scenario.values().length * ACTIONS);
    private final LongAdder fallbacks = new LongAdder();
    private final LongAdder unanswered = new LongAdder();
    private final LongAdder errors = new LongAdder();
    private final LongAccumulator firstRuleSet = new LongAccumulator(Math::min, Long.MAX_VALUE);
    private final LongAccumulator firstProfiles = new LongAccumulator(Math::min, Long.MAX_VALUE);

    /** @param answer {@code null} if the call failed */
    void add(Scenario scenario, Answer answer) {
        if (answer == null) {
            errors.increment();
            return;
        }
        counts.incrementAndGet(scenario.ordinal() * ACTIONS + answer.action().ordinal());
        if (answer.source() == Answer.Source.CLIENT_FALLBACK) {
            unanswered.increment();
            return;
        }
        if (answer.source() == Answer.Source.FALLBACK) {
            fallbacks.increment();
        }
        firstRuleSet.accumulate(answer.ruleSetVersion());
        firstProfiles.accumulate(answer.profileVersion());
    }

    long count(Scenario scenario, DecisionAction action) {
        return counts.get(scenario.ordinal() * ACTIONS + action.ordinal());
    }

    long count(Scenario scenario) {
        long sum = 0;
        for (DecisionAction action : DecisionAction.values()) {
            sum += count(scenario, action);
        }
        return sum;
    }

    long fallbacks() {
        return fallbacks.sum();
    }

    /** Requests that Prahari did not answer, so the caller decided itself. */
    long unanswered() {
        return unanswered.sum();
    }

    /** The oldest rule set that an answer came from, or 0 without answers. */
    long firstRuleSetVersion() {
        return firstRuleSet.get() == Long.MAX_VALUE ? 0 : firstRuleSet.get();
    }

    /** The oldest profiles that an answer came from, or 0 without answers. */
    long firstProfileVersion() {
        return firstProfiles.get() == Long.MAX_VALUE ? 0 : firstProfiles.get();
    }

    long errors() {
        return errors.sum();
    }

    /** One row per scenario that occurred, with the share that was not simply allowed. */
    String table() {
        StringBuilder out = new StringBuilder("%-18s %10s".formatted("scenario", "requests"));
        for (DecisionAction action : DecisionAction.values()) {
            out.append(" %10s".formatted(action));
        }
        out.append(" %12s%n".formatted("not allowed"));
        for (Scenario scenario : Scenario.values()) {
            long all = count(scenario);
            if (all == 0) {
                continue;
            }
            out.append("%-18s %,10d".formatted(scenario, all));
            for (DecisionAction action : DecisionAction.values()) {
                out.append(" %,10d".formatted(count(scenario, action)));
            }
            out.append(" %11.2f%%%n".formatted(100.0 * (all - count(scenario, DecisionAction.ALLOW)) / all));
        }
        return out.toString();
    }
}
