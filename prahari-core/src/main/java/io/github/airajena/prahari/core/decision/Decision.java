package io.github.airajena.prahari.core.decision;

import java.util.List;

/**
 * The answer to one {@link DecisionRequest}.
 *
 * @param decisionId the request's global sequence number
 * @param reasons IDs of all live rules that matched, strictest action first, then by ID; for a
 *     fallback, just its name; empty means nothing matched and the action is {@code ALLOW}
 * @param ruleSetVersion the one rule set this decision used (FR-5)
 * @param profileVersion the one profile load this decision used (FR-24)
 * @param idempotentReplay {@code true} if this is the stored answer to a repeated request
 */
public record Decision(
        long decisionId,
        DecisionAction action,
        List<String> reasons,
        long ruleSetVersion,
        long profileVersion,
        Fallback fallback,
        boolean idempotentReplay) {

    public Decision {
        reasons = List.copyOf(reasons);
    }

    Decision asReplay() {
        return new Decision(decisionId, action, reasons, ruleSetVersion, profileVersion, fallback, true);
    }
}
