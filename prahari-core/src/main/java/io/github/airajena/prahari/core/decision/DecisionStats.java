package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.rule.CompiledRule;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.stats.Histogram;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Counts what the engine decides, for metrics. Never by user, payee or request: there would be no end to
 * them. The journal has the single decisions.
 */
public final class DecisionStats {

    private final LongAdder[][] decisions = adders(Checkpoint.values().length, DecisionAction.values().length);
    private final LongAdder[][] fallbacks = adders(Checkpoint.values().length, Fallback.values().length);
    private final Histogram[] latencyNanos = new Histogram[Checkpoint.values().length];

    // A rule stays here when it leaves the rule set, because a count that vanishes looks like a restart.
    private final Map<String, LongAdder> liveMatches = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> shadowMatches = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> ruleErrors = new ConcurrentHashMap<>();

    private final LongAdder userProfileMisses = new LongAdder();
    private final LongAdder payeeProfileMisses = new LongAdder();
    private final LongAdder repeatsAnswered = new LongAdder();
    private final LongAdder repeatsWaiting = new LongAdder();
    private final LongAdder conflicts = new LongAdder();
    private final LongAdder unrecorded = new LongAdder();

    DecisionStats() {
        Arrays.setAll(latencyNanos, _ -> decisionLatency());
    }

    /** The buckets for the time a decision takes, here and in the server (11 §2.6). */
    public static Histogram decisionLatency() {
        return Histogram.ofMicros(50, 100, 250, 500, 1_000, 2_000, 5_000, 10_000, 20_000, 50_000);
    }

    private static LongAdder[][] adders(int rows, int columns) {
        LongAdder[][] all = new LongAdder[rows][columns];
        for (LongAdder[] row : all) {
            Arrays.setAll(row, _ -> new LongAdder());
        }
        return all;
    }

    /** Every rule is there from the start, with 0, so that its first match is seen as an increase. */
    void rulesChanged(RuleSet rules) {
        for (Checkpoint checkpoint : Checkpoint.values()) {
            for (CompiledRule rule : rules.rules(checkpoint)) {
                boolean live = rule.definition().mode() == RuleMode.LIVE;
                if (live) {
                    liveMatches.putIfAbsent(rule.id(), new LongAdder());
                }
                if (!live || rule.definition().rollout().percent() < 100) {
                    shadowMatches.putIfAbsent(rule.id(), new LongAdder());
                }
                ruleErrors.putIfAbsent(rule.id(), new LongAdder());
            }
        }
    }

    void decided(Checkpoint checkpoint, Decision decision, Verdict verdict, long tookNanos) {
        decisions[checkpoint.ordinal()][decision.action().ordinal()].increment();
        latencyNanos[checkpoint.ordinal()].record(tookNanos);
        if (decision.fallback() != Fallback.NONE) {
            fallbacks[checkpoint.ordinal()][decision.fallback().ordinal()].increment();
            return; // its reason is the fallback, not a rule
        }
        for (String rule : verdict.reasons()) {
            liveMatches.get(rule).increment();
        }
        for (String rule : verdict.shadowMatches()) {
            shadowMatches.get(rule).increment();
        }
        for (String rule : verdict.ruleErrors()) {
            ruleErrors.get(rule).increment();
        }
    }

    void profilesMissing(boolean user, boolean payee) {
        if (user) {
            userProfileMisses.increment();
        }
        if (payee) {
            payeeProfileMisses.increment();
        }
    }

    void repeated(boolean answered) {
        (answered ? repeatsAnswered : repeatsWaiting).increment();
    }

    void conflicted() {
        conflicts.increment();
    }

    void notRecorded() {
        unrecorded.increment();
    }

    /** Decisions made, fallbacks included. A repeated request counts once. */
    public long decisions(Checkpoint checkpoint, DecisionAction action) {
        return decisions[checkpoint.ordinal()][action.ordinal()].sum();
    }

    public long fallbacks(Checkpoint checkpoint, Fallback reason) {
        return fallbacks[checkpoint.ordinal()][reason.ordinal()].sum();
    }

    /** From the request's arrival in the engine until its decision. */
    public Histogram latencyNanos(Checkpoint checkpoint) {
        return latencyNanos[checkpoint.ordinal()];
    }

    /** Matches by rule ID, for every rule that was live since the start. */
    public Map<String, Long> liveMatches() {
        return sums(liveMatches);
    }

    /**
     * Matches by rule ID that changed nothing, for every rule that was in shadow mode or live for only a part
     * of the payers since the start.
     */
    public Map<String, Long> shadowMatches() {
        return sums(shadowMatches);
    }

    /** Failed evaluations by rule ID. */
    public Map<String, Long> ruleErrors() {
        return sums(ruleErrors);
    }

    private static Map<String, Long> sums(Map<String, LongAdder> of) {
        Map<String, Long> all = new TreeMap<>();
        of.forEach((rule, count) -> all.put(rule, count.sum()));
        return all;
    }

    /** Decisions for a payer without a profile. */
    public long userProfileMisses() {
        return userProfileMisses.sum();
    }

    /** Decisions for a payee without a profile. */
    public long payeeProfileMisses() {
        return payeeProfileMisses.sum();
    }

    /** Repeated requests whose first copy had its answer already. */
    public long repeatsAnswered() {
        return repeatsAnswered.sum();
    }

    /** Repeated requests that had to wait for the answer of the first copy. */
    public long repeatsWaiting() {
        return repeatsWaiting.sum();
    }

    /** Requests refused because their ID was used for different details. */
    public long conflicts() {
        return conflicts.sum();
    }

    /** Overload fallbacks with no journal record, because the journal had no room. */
    public long unrecorded() {
        return unrecorded.sum();
    }
}
