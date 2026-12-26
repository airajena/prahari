package io.github.airajena.prahari.core.replay;

import io.github.airajena.prahari.core.decision.ActiveRules;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.decision.Verdict;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.journal.JournaledFact;
import io.github.airajena.prahari.core.rule.Facts;
import io.github.airajena.prahari.core.rule.FeatureTable;
import java.util.List;

/**
 * Runs the rules again on the facts a journal record holds, and checks that they say the same
 * (FR-40). Needs no counters, so it is fast and records can be checked in any order.
 */
public final class FactsReplay {

    private FactsReplay() {}

    /**
     * Decides again.
     *
     * @param rules the rule set of {@code decision.ruleSetVersion()}
     * @throws IllegalArgumentException if the recorded facts are not the ones this rule set reads
     */
    public static Verdict replay(JournaledDecision decision, ActiveRules rules) {
        if (decision.fallback() != Fallback.NONE) {
            return rules.fallback(decision.request(), decision.fallback());
        }
        Facts facts = rules.ruleSet().newFacts();
        rules.setRequestFacts(decision.request(), facts);
        List<FeatureTable.Entry> wanted =
                rules.ruleSet().features().readAt(decision.request().checkpoint());
        if (wanted.size() != decision.facts().size()) {
            throw new IllegalArgumentException(
                    "the record has " + decision.facts().size() + " facts, but rule set "
                            + rules.ruleSet().version() + " reads " + wanted.size());
        }
        for (int i = 0; i < wanted.size(); i++) {
            FeatureTable.Entry entry = wanted.get(i);
            JournaledFact fact = decision.facts().get(i);
            if (fact.featureId() != entry.id()) {
                throw new IllegalArgumentException(
                        "fact " + i + " is feature " + fact.featureId() + ", expected " + entry.id());
            }
            facts.setLong(entry.slot(), fact.value());
            if (entry instanceof FeatureTable.Entry.Counter counter && counter.saturatedSlot() >= 0) {
                facts.setBool(counter.saturatedSlot(), fact.saturated());
            }
        }
        return rules.evaluate(decision.request().checkpoint(), facts);
    }

    /** Returns what differs between the record and a replay of it, or {@code null} if nothing does. */
    public static String mismatch(JournaledDecision decision, ActiveRules rules) {
        Verdict again;
        try {
            again = replay(decision, rules);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        List<String> ids = rules.ruleSet().ruleIds();
        List<String> reasons = decision.fallback() == Fallback.NONE
                ? names(decision.reasons(), ids)
                : List.of(decision.fallback().name());
        Verdict recorded =
                new Verdict(decision.action(), reasons, names(decision.shadowMatches(), ids), again.ruleErrors());
        if (!again.equals(recorded) || again.ruleErrors().isEmpty() == decision.ruleError()) {
            return "live said " + recorded + (decision.ruleError() ? " with" : " without")
                    + " rule errors, replay says " + again;
        }
        return null;
    }

    private static List<String> names(List<Integer> positions, List<String> ids) {
        return positions.stream().map(ids::get).toList();
    }
}
