package io.github.airajena.prahari.sim;

import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.sim.traffic.Scenario;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

/** Counts which scenario got which answer. Safe from any thread. */
final class Outcomes {

    private static final int ACTIONS = DecisionAction.values().length;

    private final AtomicLongArray counts = new AtomicLongArray(Scenario.values().length * ACTIONS);
    private final LongAdder fallbacks = new LongAdder();
    private final LongAdder errors = new LongAdder();

    /** @param decision the answer, or {@code null} if the call failed */
    void add(Scenario scenario, Decision decision) {
        if (decision == null) {
            errors.increment();
            return;
        }
        counts.incrementAndGet(scenario.ordinal() * ACTIONS + decision.action().ordinal());
        if (decision.fallback() != Fallback.NONE) {
            fallbacks.increment();
        }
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
