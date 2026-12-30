package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.profile.Blocklist;
import io.github.airajena.prahari.core.profile.PayeeProfile;
import io.github.airajena.prahari.core.profile.UserProfile;
import io.github.airajena.prahari.core.rule.CheckpointPlan;
import io.github.airajena.prahari.core.rule.CompiledRule;
import io.github.airajena.prahari.core.rule.Fact;
import io.github.airajena.prahari.core.rule.FactSlots;
import io.github.airajena.prahari.core.rule.Facts;
import io.github.airajena.prahari.core.rule.FeatureField;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.shard.CounterLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * A rule set plus everything about it that can be worked out once, at publish, instead of on every
 * request: which keys to send to the shards, where each reply value goes, and the rules in the order
 * their reasons are reported.
 *
 * <p>Also the one place that turns facts into a {@link Verdict}, for live decisions and for replay.
 */
public final class ActiveRules {

    /**
     * Copies one counter from a shard reply into the facts.
     *
     * @param spec the counter's position among its entity's counters in the reply
     * @param valueSlot where the value goes, or -1 if no rule reads it
     * @param saturatedSlot where the saturated flag goes, or -1 if no rule reads it
     */
    public record CounterRead(EntityType entity, int spec, int valueSlot, int saturatedSlot) {}

    public record FieldRead(FeatureField field, int slot) {}

    /**
     * What a request at one checkpoint does.
     *
     * @param entities the keys to read or add to
     * @param counters in the order of {@code FeatureTable.readAt}, where they come first
     * @param storedFields values from a profile or the blocklist
     * @param rules strictest action first, then by ID (04 §12.2)
     */
    public record Plan(
            List<EntityType> entities,
            List<CounterRead> counters,
            List<FieldRead> requestFields,
            List<FieldRead> storedFields,
            List<CompiledRule> rules) {}

    private final RuleSet ruleSet;
    private final CounterLayout layout;
    private final Map<Checkpoint, Plan> plans = new EnumMap<>(Checkpoint.class);
    private final Map<EventType, List<EntityType>> countedBy = new EnumMap<>(EventType.class);

    public ActiveRules(RuleSet ruleSet) {
        this.ruleSet = ruleSet;
        this.layout = ruleSet.counterLayout();
        for (Checkpoint checkpoint : Checkpoint.values()) {
            plans.put(checkpoint, planFor(checkpoint));
        }
        for (EventType type : EventType.values()) {
            countedBy.put(
                    type,
                    Arrays.stream(EntityType.values())
                            .filter(entity -> layout.specsFor(entity).stream().anyMatch(spec -> spec.event() == type))
                            .toList());
        }
    }

    private Plan planFor(Checkpoint checkpoint) {
        CheckpointPlan needs = ruleSet.plan(checkpoint);
        FactSlots slots = ruleSet.slots();

        List<EntityType> entities = new ArrayList<>();
        for (EntityType entity : EntityType.values()) {
            if (needs.read().stream().anyMatch(s -> s.entity() == entity)
                    || needs.add().stream().anyMatch(s -> s.entity() == entity)) {
                entities.add(entity);
            }
        }
        List<CounterRead> counters = new ArrayList<>();
        for (CounterSpec spec : needs.read()) {
            counters.add(new CounterRead(
                    spec.entity(),
                    layout.specsFor(spec.entity()).indexOf(spec),
                    slots.slotOf(new Fact.Counter(spec)),
                    slots.slotOf(new Fact.Saturated(spec))));
        }
        List<CompiledRule> rules = ruleSet.rules(checkpoint).stream()
                .sorted(Comparator.comparing((CompiledRule r) -> r.definition().action())
                        .reversed()
                        .thenComparing(CompiledRule::id))
                .toList();
        return new Plan(
                List.copyOf(entities),
                List.copyOf(counters),
                fieldReads(needs.requestFields()),
                fieldReads(needs.storedFields()),
                rules);
    }

    private List<FieldRead> fieldReads(List<FeatureField> fields) {
        return fields.stream()
                .map(f -> new FieldRead(f, ruleSet.slots().slotOf(new Fact.Field(f))))
                .toList();
    }

    /** Runs every rule of the request's checkpoint on these facts. */
    public Verdict evaluate(DecisionRequest request, Facts facts) {
        DecisionAction action = DecisionAction.ALLOW;
        List<String> reasons = new ArrayList<>();
        List<String> shadowMatches = new ArrayList<>(0);
        List<String> ruleErrors = new ArrayList<>(0);
        for (CompiledRule rule : plan(request.checkpoint()).rules()) {
            switch (rule.evaluate(facts)) {
                case NO_MATCH -> {}
                case ERROR -> ruleErrors.add(rule.id());
                case MATCH -> {
                    if (rule.definition().mode() == RuleMode.SHADOW
                            || !rule.definition().rollout().isLiveFor(rule.id(), request.userId())) {
                        shadowMatches.add(rule.id());
                    } else {
                        if (reasons.isEmpty()) {
                            // rules are sorted strictest first, so the first match decides
                            action = DecisionAction.of(rule.definition().action());
                        }
                        reasons.add(rule.id());
                    }
                }
            }
        }
        return new Verdict(action, reasons, shadowMatches, ruleErrors);
    }

    /** The answer when the rules could not run: allow small amounts, review large ones (FR-8). */
    public Verdict fallback(DecisionRequest request, Fallback fallback) {
        boolean allow = request.checkpoint() == Checkpoint.ADD_PAYEE
                || request.amountPaise() <= ruleSet.config().fallbackThresholdPaise();
        return new Verdict(
                allow ? DecisionAction.ALLOW : DecisionAction.REVIEW, List.of(fallback.name()), List.of(), List.of());
    }

    /** Fills in the facts that come straight from the request. */
    public void setRequestFacts(DecisionRequest request, Facts out) {
        for (FieldRead read : plan(request.checkpoint()).requestFields()) {
            int slot = read.slot();
            switch (read.field()) {
                case TXN_AMOUNT -> out.setLong(slot, request.amountPaise());
                case TXN_MERCHANT_CATEGORY -> out.setString(slot, request.merchantCategory());
                case DEVICE_IS_NEW -> out.setBool(slot, request.deviceIsNew());
                case PAYEE_IS_NEW -> out.setBool(slot, request.payeeIsNew());
                default -> throw new IllegalStateException(read.field() + " is not available yet");
            }
        }
    }

    /**
     * Fills in one fact from the profiles.
     *
     * @param knownUser the payer's profile, or {@code null} if there is none: rules then see the defaults (FR-25)
     * @param knownPayee likewise for the payee
     */
    public static void setProfileFact(
            FeatureField field, int slot, UserProfile knownUser, PayeeProfile knownPayee, Facts out) {
        UserProfile user = knownUser == null ? UserProfile.MISSING : knownUser;
        PayeeProfile payee = knownPayee == null ? PayeeProfile.MISSING : knownPayee;
        switch (field) {
            case PROFILE_USER_EXISTS -> out.setBool(slot, knownUser != null);
            case PROFILE_USER_ACCOUNT_AGE_DAYS -> out.setLong(slot, user.accountAgeDays());
            case PROFILE_USER_TXN_COUNT_30D -> out.setLong(slot, user.txnCount30d());
            case PROFILE_USER_AVG_AMOUNT_30D -> out.setLong(slot, user.avgAmount30dPaise());
            case PROFILE_USER_MAX_AMOUNT_30D -> out.setLong(slot, user.maxAmount30dPaise());
            case PROFILE_PAYEE_EXISTS -> out.setBool(slot, knownPayee != null);
            case PROFILE_PAYEE_ACCOUNT_AGE_DAYS -> out.setLong(slot, payee.accountAgeDays());
            case PROFILE_PAYEE_DISTINCT_PAYERS_30D -> out.setLong(slot, payee.distinctPayers30d());
            case PROFILE_PAYEE_IS_MERCHANT -> out.setBool(slot, payee.merchant());
            default -> throw new IllegalStateException(field + " is not a profile field");
        }
    }

    /** Fills in whether the device or payee of a request was on the blocklist at a moment. */
    public static void setBlocklistFact(
            FeatureField field, int slot, DecisionRequest request, long micros, Blocklist blocklist, Facts out) {
        out.setBool(
                slot,
                switch (field) {
                    case DEVICE_BLOCKLISTED -> blocklist.contains(EntityType.DEVICE, request.deviceId(), micros);
                    case PAYEE_BLOCKLISTED -> blocklist.contains(EntityType.PAYEE, request.payeeId(), micros);
                    default -> throw new IllegalStateException(field + " is not about the blocklist");
                });
    }

    /** Whose counters change with an event of this type. */
    public List<EntityType> countedBy(EventType type) {
        return countedBy.get(type);
    }

    public RuleSet ruleSet() {
        return ruleSet;
    }

    public CounterLayout layout() {
        return layout;
    }

    public Plan plan(Checkpoint checkpoint) {
        return plans.get(checkpoint);
    }
}
