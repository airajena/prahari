package io.github.airajena.prahari.core.replay;

import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.decision.ActiveRules;
import io.github.airajena.prahari.core.journal.JournalReader;
import io.github.airajena.prahari.core.journal.JournaledDecision;
import io.github.airajena.prahari.core.journal.JournaledEvent;
import io.github.airajena.prahari.core.journal.JournaledFact;
import io.github.airajena.prahari.core.rule.FeatureTable;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Proves, or disproves, that a journal can be replayed exactly: runs the rules again on every recorded
 * fact (FR-40), rebuilds every counter from the events, and compares both with what the live engine
 * recorded (FR-41).
 */
public final class ReplayCheck {

    /** Mismatches described in full. The rest are only counted. */
    private static final int MAX_DETAILS = 20;

    /**
     * What was compared and what differed.
     *
     * @param decisions records read
     * @param counterValues recorded counter values compared with rebuilt ones
     * @param decisionMismatches records where the rules now say something else
     * @param counterMismatches counter values that differ although nothing is missing: always a bug
     * @param mismatchesAfterLoss counter values that differ after a gap or an unknown rule set, which
     *     explains it
     * @param unknownRuleSets events whose rule set is not known, so they could not be compared
     * @param damage unreadable parts of the journal
     * @param details the first mismatches, in words
     */
    public record Report(
            long decisions,
            long counterValues,
            long decisionMismatches,
            long counterMismatches,
            long mismatchesAfterLoss,
            long unknownRuleSets,
            long unknownShardSeqs,
            long duplicates,
            List<CounterReplay.Gap> gaps,
            List<JournalReader.Damage> damage,
            List<String> details) {

        /** Every decision and every counter value is explained, and none is a bug. */
        public boolean matches() {
            return decisionMismatches == 0 && counterMismatches == 0;
        }

        /** On top of {@link #matches}, nothing was missing, so nothing had to be left out. */
        public boolean isComplete() {
            return matches()
                    && mismatchesAfterLoss == 0
                    && unknownRuleSets == 0
                    && unknownShardSeqs == 0
                    && gaps.isEmpty()
                    && damage.isEmpty();
        }
    }

    private long decisions;
    private long counterValues;
    private long decisionMismatches;
    private long counterMismatches;
    private long mismatchesAfterLoss;
    private final List<CounterReplay.Gap> gaps = new ArrayList<>();
    private final List<JournalReader.Damage> damage = new ArrayList<>();
    private final List<String> details = new ArrayList<>();

    private ReplayCheck() {}

    /** Checks a whole journal. It must start with the first event ever, or with 24 quiet hours before it. */
    public static Report run(Path journalDir, RuleSetHistory history) throws IOException {
        return new ReplayCheck().check(new JournalReader(journalDir), history);
    }

    private Report check(JournalReader journal, RuleSetHistory history) throws IOException {
        CounterReplay counters = new CounterReplay(history, new CounterReplay.Listener() {
            @Override
            public boolean readsCounters() {
                return true;
            }

            @Override
            public void applied(JournaledDecision decision, ActiveRules rules, ShardRequest reply, boolean exact) {
                if (rules.ruleSet().version() == decision.ruleSetVersion()) {
                    compareCounters(decision, rules, reply, exact);
                }
            }

            @Override
            public void gap(CounterReplay.Gap gap) {
                gaps.add(gap);
            }
        });
        journal.read(new JournalReader.Visitor() {
            @Override
            public void segment(String file, long bootId, int shardCount) {
                counters.segment(file, bootId, shardCount);
            }

            @Override
            public void decision(JournaledDecision decision) {
                decisions++;
                ActiveRules rules = history.exactly(decision.ruleSetVersion());
                String mismatch = rules == null ? null : FactsReplay.mismatch(decision, rules);
                if (mismatch != null) {
                    decisionMismatches++;
                    describe(decision, mismatch);
                }
                counters.decision(decision);
            }

            @Override
            public void other(JournaledEvent event) {
                counters.other(event);
            }

            @Override
            public void damage(JournalReader.Damage d) {
                damage.add(d);
            }
        });
        counters.finish();
        return new Report(
                decisions,
                counterValues,
                decisionMismatches,
                counterMismatches,
                mismatchesAfterLoss,
                counters.unknownRuleSets(),
                counters.unknownShardSeqs(),
                counters.duplicates(),
                List.copyOf(gaps),
                List.copyOf(damage),
                List.copyOf(details));
    }

    private void compareCounters(JournaledDecision decision, ActiveRules rules, ShardRequest reply, boolean exact) {
        if (decision.facts().isEmpty()) {
            return; // a fallback: the live decision never looked at its counters
        }
        List<FeatureTable.Entry> entries =
                rules.ruleSet().features().readAt(decision.request().checkpoint());
        List<ActiveRules.CounterRead> reads =
                rules.plan(decision.request().checkpoint()).counters();
        for (int i = 0; i < reads.size(); i++) {
            ActiveRules.CounterRead read = reads.get(i);
            int key = keyOf(read.entity(), reply);
            if (key < 0) {
                continue; // in another shard, so in another reply
            }
            JournaledFact live = decision.facts().get(i);
            long value = reply.value(key, read.spec());
            boolean saturated = reply.saturated(key, read.spec());
            counterValues++;
            if (live.value() == value && live.saturated() == saturated) {
                continue;
            }
            if (exact) {
                counterMismatches++;
            } else {
                mismatchesAfterLoss++;
            }
            String counter =
                    rules.ruleSet().features().names().get(entries.get(i).id());
            describe(
                    decision,
                    counter + " was " + live.value() + (live.saturated() ? " (saturated)" : "")
                            + " live, recompute gives " + value + (saturated ? " (saturated)" : "")
                            + (exact ? "" : ", after a loss"));
        }
    }

    /**
     * The negative control: rebuilds the live counters in global sequence order, which is wrong, and counts
     * the recorded values that come out different (ADR-007). If this were always 0, the per-shard numbers
     * would not be needed, or the traffic would not test them.
     *
     * @param rules the only rule set the journal used
     */
    public static long globalOrderMismatches(Path journalDir, RuleSet rules) throws IOException {
        long[] wrong = new long[1];
        NeverLiveCounters counters = new NeverLiveCounters(rules.counterLayout().specs(), (decision, values) -> {
            if (decision.facts().isEmpty()) {
                return; // a fallback
            }
            List<FeatureTable.Entry> read =
                    rules.features().readAt(decision.request().checkpoint());
            for (int i = 0; i < read.size(); i++) {
                if (read.get(i) instanceof FeatureTable.Entry.Counter c
                        && values.value(c.spec()) != decision.facts().get(i).value()) {
                    wrong[0]++;
                }
            }
        });
        new JournalReader(journalDir).read(counters);
        counters.finish();
        return wrong[0];
    }

    private static int keyOf(EntityType entity, ShardRequest reply) {
        for (int k = 0; k < reply.keyCount(); k++) {
            if (reply.entity(k) == entity) {
                return k;
            }
        }
        return -1;
    }

    private void describe(JournaledDecision decision, String what) {
        if (details.size() < MAX_DETAILS) {
            details.add("decision " + decision.sequence() + " ("
                    + decision.request().requestId() + "): " + what);
        }
    }
}
