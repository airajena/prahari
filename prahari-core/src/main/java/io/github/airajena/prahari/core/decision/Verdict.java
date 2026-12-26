package io.github.airajena.prahari.core.decision;

import java.util.List;

/**
 * What the rules, or the fallback, say about one request. The live pipeline and replay both get it
 * from {@link ActiveRules}, so they cannot drift apart.
 *
 * @param reasons IDs of the live rules that matched, strictest action first, then by ID; for a
 *     fallback, just its name
 * @param shadowMatches IDs of the shadow rules that matched
 * @param ruleErrors IDs of the rules that failed on these facts
 */
public record Verdict(
        DecisionAction action, List<String> reasons, List<String> shadowMatches, List<String> ruleErrors) {

    public Verdict {
        reasons = List.copyOf(reasons);
        shadowMatches = List.copyOf(shadowMatches);
        ruleErrors = List.copyOf(ruleErrors);
    }
}
