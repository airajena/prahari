package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.rule.CheckpointPlan;
import io.github.airajena.prahari.core.rule.CompiledRule;
import io.github.airajena.prahari.core.rule.Fact;
import io.github.airajena.prahari.core.rule.FactSlots;
import io.github.airajena.prahari.core.rule.FeatureField;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.shard.CounterLayout;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * A rule set plus everything about it that can be worked out once, at publish, instead of on every
 * request: which keys to send to the shards, where each reply value goes, and the rules in the order
 * their reasons are reported.
 */
final class ActiveRules {

    /**
     * Copies one counter from a shard reply into the facts.
     *
     * @param spec the counter's position among its entity's counters in the reply
     * @param valueSlot where the value goes, or -1 if no rule reads it
     * @param saturatedSlot where the saturated flag goes, or -1 if no rule reads it
     */
    record CounterRead(EntityType entity, int spec, int valueSlot, int saturatedSlot) {}

    record FieldRead(FeatureField field, int slot) {}

    /**
     * What a request at one checkpoint does.
     *
     * @param entities the keys to read or add to
     * @param rules strictest action first, then by ID (04 §12.2)
     */
    record Plan(
            List<EntityType> entities, List<CounterRead> counters, List<FieldRead> fields, List<CompiledRule> rules) {}

    private final RuleSet ruleSet;
    private final CounterLayout layout;
    private final Map<Checkpoint, Plan> plans = new EnumMap<>(Checkpoint.class);

    ActiveRules(RuleSet ruleSet) {
        this.ruleSet = ruleSet;
        this.layout = ruleSet.counterLayout();
        for (Checkpoint checkpoint : Checkpoint.values()) {
            plans.put(checkpoint, planFor(checkpoint));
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
        List<FieldRead> fields = new ArrayList<>();
        needs.requestFields().forEach(f -> fields.add(new FieldRead(f, slots.slotOf(new Fact.Field(f)))));
        needs.profileFields().forEach(f -> fields.add(new FieldRead(f, slots.slotOf(new Fact.Field(f)))));

        List<CompiledRule> rules = ruleSet.rules(checkpoint).stream()
                .sorted(Comparator.comparing((CompiledRule r) -> r.definition().action())
                        .reversed()
                        .thenComparing(CompiledRule::id))
                .toList();
        return new Plan(List.copyOf(entities), List.copyOf(counters), List.copyOf(fields), rules);
    }

    RuleSet ruleSet() {
        return ruleSet;
    }

    CounterLayout layout() {
        return layout;
    }

    Plan plan(Checkpoint checkpoint) {
        return plans.get(checkpoint);
    }
}
