package io.github.airajena.prahari.sim.loadgen;

import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.Fallback;
import java.util.List;

/**
 * What the caller of Prahari does with one request.
 *
 * @param ruleSetVersion the rule set that Prahari used, or 0 if it gave no answer
 * @param profileVersion the profiles that Prahari used, or 0 if it gave no answer
 */
public record Answer(
        DecisionAction action, List<String> reasons, Source source, long ruleSetVersion, long profileVersion) {

    /** Who decided. */
    public enum Source {
        RULES,
        /** Prahari, without its rules: it was too slow or too busy. */
        FALLBACK,
        /** The caller itself, because Prahari did not answer at all. */
        CLIENT_FALLBACK
    }

    public static Answer of(Decision decision) {
        return new Answer(
                decision.action(),
                decision.reasons(),
                decision.fallback() == Fallback.NONE ? Source.RULES : Source.FALLBACK,
                decision.ruleSetVersion(),
                decision.profileVersion());
    }
}
