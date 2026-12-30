package io.github.airajena.prahari.core.journal;

import io.github.airajena.prahari.core.counter.CounterTable;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.DecisionRecord;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.decision.ShardTouch;
import io.github.airajena.prahari.core.rule.FeatureField;
import io.github.airajena.prahari.core.rule.FeatureTable;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.rule.RuleType;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.util.ArrayList;
import java.util.List;

/**
 * One {@code DECISION} record exactly as it is on disk (06 §3.5). Rules and features are numbers
 * here; the rule set of {@code ruleSetVersion} turns them back into names.
 *
 * @param ruleError at least one rule failed on these facts
 * @param reasons positions of the live rules that matched, in {@link RuleSet#ruleIds}
 * @param shadowMatches positions of the shadow rules that matched
 */
public record JournaledDecision(
        long sequence,
        long receiveMicros,
        DecisionRequest request,
        long fingerprint,
        long ruleSetVersion,
        long profileVersion,
        DecisionAction action,
        Fallback fallback,
        boolean ruleError,
        long latencyMicros,
        long gatherMicros,
        List<ShardTouch> shardTouches,
        List<JournaledFact> facts,
        List<Integer> reasons,
        List<Integer> shadowMatches)
        implements JournaledEvent {

    public JournaledDecision {
        shardTouches = List.copyOf(shardTouches);
        facts = List.copyOf(facts);
        reasons = List.copyOf(reasons);
        shadowMatches = List.copyOf(shadowMatches);
    }

    /** Replaces the names in a finished decision by numbers. */
    public static JournaledDecision of(DecisionRecord record) {
        RuleSet rules = record.ruleSet();
        Decision decision = record.decision();
        boolean rulesRan = decision.fallback() == Fallback.NONE;
        return new JournaledDecision(
                decision.decisionId(),
                record.receiveMicros(),
                record.request(),
                record.fingerprint(),
                decision.ruleSetVersion(),
                decision.profileVersion(),
                decision.action(),
                decision.fallback(),
                !record.ruleErrors().isEmpty(),
                record.latencyMicros(),
                record.gatherMicros(),
                record.shardTouches(),
                rulesRan ? facts(record) : List.of(),
                rulesRan ? positions(decision.reasons(), rules) : List.of(),
                positions(record.shadowMatches(), rules));
    }

    /** {@code true} if the payee's counters were spread over all shards. Its key is then one of its parts. */
    public boolean payeeIsSplit() {
        return shardTouches.stream().anyMatch(this::hasPartOfPayee);
    }

    private boolean hasPartOfPayee(ShardTouch touch) {
        for (ShardTouch.Key key : touch.keys()) {
            if (key.entity() == EntityType.PAYEE) {
                return key.keyHash() != KeyHashing.payee(request.payeeId());
            }
        }
        return false;
    }

    @Override
    public void repeatIn(ShardRequest message, ShardTouch touch) {
        message.event(
                receiveMicros,
                request.checkpoint(),
                request.amountPaise(),
                hasPartOfPayee(touch) ? CounterTable.MANY_PAYERS : KeyHashing.user(request.userId()));
    }

    private static List<Integer> positions(List<String> ruleIds, RuleSet rules) {
        return ruleIds.stream().map(rules::positionOf).toList();
    }

    private static List<JournaledFact> facts(DecisionRecord record) {
        List<FeatureTable.Entry> read =
                record.ruleSet().features().readAt(record.request().checkpoint());
        List<JournaledFact> out = new ArrayList<>(read.size());
        for (FeatureTable.Entry entry : read) {
            long value = record.facts().getLong(entry.slot());
            out.add(
                    switch (entry) {
                        case FeatureTable.Entry.Counter c
                        when c.saturatedSlot() >= 0 ->
                            new JournaledFact(
                                    c.id(),
                                    JournaledFact.Type.DISTINCT,
                                    value,
                                    record.facts().getBool(c.saturatedSlot()),
                                    false);
                        case FeatureTable.Entry.Counter c ->
                            new JournaledFact(c.id(), JournaledFact.Type.LONG, value, false, false);
                        case FeatureTable.Entry.Profile p ->
                            new JournaledFact(
                                    p.id(),
                                    p.field().type() == RuleType.BOOLEAN
                                            ? JournaledFact.Type.BOOL
                                            : JournaledFact.Type.LONG,
                                    value,
                                    false,
                                    isMissing(p.field(), record));
                    });
        }
        return out;
    }

    private static boolean isMissing(FeatureField field, DecisionRecord record) {
        return switch (field) {
            case PROFILE_USER_EXISTS,
                    PROFILE_USER_ACCOUNT_AGE_DAYS,
                    PROFILE_USER_TXN_COUNT_30D,
                    PROFILE_USER_AVG_AMOUNT_30D,
                    PROFILE_USER_MAX_AMOUNT_30D -> record.userProfileMissing();
            case PROFILE_PAYEE_EXISTS,
                    PROFILE_PAYEE_ACCOUNT_AGE_DAYS,
                    PROFILE_PAYEE_DISTINCT_PAYERS_30D,
                    PROFILE_PAYEE_IS_MERCHANT -> record.payeeProfileMissing();
            case TXN_AMOUNT,
                    TXN_MERCHANT_CATEGORY,
                    DEVICE_IS_NEW,
                    PAYEE_IS_NEW,
                    DEVICE_BLOCKLISTED,
                    PAYEE_BLOCKLISTED -> throw new IllegalArgumentException(field + " is not a profile field");
        };
    }
}
