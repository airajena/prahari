package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.rule.Facts;
import io.github.airajena.prahari.core.rule.RuleSet;
import java.util.List;

/**
 * Everything the journal keeps about one decision: enough to explain it, to run the rules again on
 * the same facts, and to rebuild the counters (06 §3.5).
 *
 * @param facts what the rules saw, in {@code ruleSet}'s slots; {@code null} for a fallback, where no
 *     rule ran
 * @param shadowMatches IDs of shadow rules that matched; they never affect the decision (FR-6)
 * @param ruleErrors IDs of rules that failed on these facts, such as by dividing by zero
 * @param userProfileMissing the user's profile facts are defaults (FR-25)
 * @param payeeProfileMissing the payee's profile facts are defaults
 * @param handedOffNanos {@link System#nanoTime()} when the journal thread was given this record
 */
public record DecisionRecord(
        DecisionRequest request,
        long fingerprint,
        long receiveMicros,
        Decision decision,
        RuleSet ruleSet,
        Facts facts,
        List<String> shadowMatches,
        List<String> ruleErrors,
        boolean userProfileMissing,
        boolean payeeProfileMissing,
        List<ShardTouch> shardTouches,
        long latencyMicros,
        long gatherMicros,
        long handedOffNanos)
        implements JournalRecord {

    public DecisionRecord {
        shadowMatches = List.copyOf(shadowMatches);
        ruleErrors = List.copyOf(ruleErrors);
        shardTouches = List.copyOf(shardTouches);
    }
}
