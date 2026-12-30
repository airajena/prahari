package io.github.airajena.prahari.core.rule;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.shard.CounterLayout;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * An immutable, versioned set of compiled rules: what one publish produces (design doc §10).
 *
 * <p>Holds the {@code SHADOW} and {@code LIVE} rules per checkpoint, sorted by ID, the merged
 * feature plan per checkpoint, the counter layout the shards must keep, and the configuration that
 * travels with the rules (FR-10). All rules share one {@link FactSlots}, so one {@link Facts}
 * object per request serves every rule.
 *
 * <p>Building is all or nothing: if any rule fails to compile or a limit is crossed, {@link
 * #compile} throws and no rule set exists (FR-33). A request reads the current rule set once and
 * uses it to the end, so swapping in a new one is a single reference write.
 */
public final class RuleSet {

    public static final int MAX_ACTIVE_RULES = 500;
    public static final int MAX_COUNTERS = 64;

    private final long version;
    private final RuleSetConfig config;
    private final Map<Checkpoint, List<CompiledRule>> rules;
    private final Map<Checkpoint, CheckpointPlan> plans;
    private final List<CounterSpec> counters;
    private final FactSlots slots;
    private final List<String> ruleIds;
    private final Map<String, Integer> rulePositions;
    private final FeatureTable features;

    private RuleSet(
            long version,
            RuleSetConfig config,
            Map<Checkpoint, List<CompiledRule>> rules,
            Map<Checkpoint, CheckpointPlan> plans,
            List<CounterSpec> counters,
            FactSlots slots,
            List<String> ruleIds) {
        this.version = version;
        this.config = config;
        this.rules = rules;
        this.plans = plans;
        this.counters = counters;
        this.slots = slots;
        this.ruleIds = ruleIds;
        Map<String, Integer> positions = new HashMap<>();
        for (int i = 0; i < ruleIds.size(); i++) {
            positions.put(ruleIds.get(i), i);
        }
        this.rulePositions = Map.copyOf(positions);
        this.features = new FeatureTable(counters, plans, slots);
    }

    /**
     * Compiles every {@code SHADOW} and {@code LIVE} rule into a new rule set. {@code DRAFT} and
     * {@code DISABLED} rules are ignored.
     *
     * @throws RuleSetException listing every problem, if any rule fails or a limit is crossed
     */
    public static RuleSet compile(long version, RuleSetConfig config, Collection<RuleDefinition> definitions)
            throws RuleSetException {
        Objects.requireNonNull(config, "config");
        List<RuleDefinition> active = definitions.stream()
                .filter(d -> d.mode().isActive())
                .sorted(Comparator.comparing(RuleDefinition::id, Comparator.nullsFirst(Comparator.naturalOrder())))
                .toList();

        List<String> limits = new ArrayList<>();
        List<CompileResult> failed = new ArrayList<>();
        if (active.size() > MAX_ACTIVE_RULES) {
            limits.add(
                    "rule set has " + active.size() + " SHADOW and LIVE rules (the limit is " + MAX_ACTIVE_RULES + ")");
        }
        Set<String> seen = new HashSet<>();
        for (RuleDefinition d : active) {
            if (d.id() != null && !seen.add(d.id())) {
                limits.add(d.id() + ": the rule ID appears more than once");
            }
        }

        RuleCompiler compiler = new RuleCompiler();
        FactSlots slots = new FactSlots();
        Map<Checkpoint, List<CompiledRule>> byCheckpoint = new EnumMap<>(Checkpoint.class);
        for (Checkpoint c : Checkpoint.values()) {
            byCheckpoint.put(c, new ArrayList<>());
        }
        for (RuleDefinition d : active) {
            CompileResult result = compiler.compile(d, slots);
            if (result.isSuccess()) {
                byCheckpoint.get(d.checkpoint()).add(result.compiled());
            } else {
                failed.add(result);
            }
        }

        Set<CounterSpec> all = new TreeSet<>(FeaturePlan.COUNTER_ORDER);
        byCheckpoint
                .values()
                .forEach(list -> list.forEach(r -> all.addAll(r.plan().counters())));
        if (all.size() > MAX_COUNTERS) {
            limits.add("rule set uses " + all.size() + " different counters (the limit is " + MAX_COUNTERS + ")");
        }
        if (!limits.isEmpty() || !failed.isEmpty()) {
            throw new RuleSetException(limits, failed);
        }

        // A rule may read only a distinct counter's value or only its saturated flag. The journal always
        // records both, so both need a slot.
        for (CounterSpec spec : all) {
            if (spec.kind() == CounterKind.DISTINCT) {
                slots.assign(new Fact.Counter(spec));
                slots.assign(new Fact.Saturated(spec));
            }
        }

        Map<Checkpoint, CheckpointPlan> plans = new EnumMap<>(Checkpoint.class);
        Map<Checkpoint, List<CompiledRule>> frozen = new EnumMap<>(Checkpoint.class);
        for (Checkpoint c : Checkpoint.values()) {
            List<CompiledRule> here = List.copyOf(byCheckpoint.get(c));
            frozen.put(c, here);
            List<CounterSpec> add =
                    all.stream().filter(s -> s.event() == c.eventType()).toList();
            plans.put(
                    c,
                    new CheckpointPlan(
                            union(here, p -> p.counters(), FeaturePlan.COUNTER_ORDER),
                            add,
                            union(here, FeaturePlan::storedFields, Comparator.naturalOrder()),
                            union(here, FeaturePlan::requestFields, Comparator.naturalOrder())));
        }
        List<String> ruleIds = active.stream().map(RuleDefinition::id).toList();
        return new RuleSet(version, config, frozen, plans, List.copyOf(all), slots, ruleIds);
    }

    private static <T> List<T> union(
            List<CompiledRule> rules, Function<FeaturePlan, List<T>> part, Comparator<? super T> order) {
        Set<T> out = new TreeSet<>(order);
        rules.forEach(r -> out.addAll(part.apply(r.plan())));
        return List.copyOf(out);
    }

    public long version() {
        return version;
    }

    public RuleSetConfig config() {
        return config;
    }

    public int languageVersion() {
        return RuleCompiler.LANGUAGE_VERSION;
    }

    /** The active rules of one checkpoint, sorted by ID. */
    public List<CompiledRule> rules(Checkpoint checkpoint) {
        return rules.get(checkpoint);
    }

    public CheckpointPlan plan(Checkpoint checkpoint) {
        return plans.get(checkpoint);
    }

    /** Every counter any active rule reads: exactly what the shards must keep (FR-19). */
    public CounterLayout counterLayout() {
        return new CounterLayout(counters);
    }

    /** IDs of every active rule at any checkpoint, sorted. The journal stores positions in this list. */
    public List<String> ruleIds() {
        return ruleIds;
    }

    /** Where a rule sits in {@link #ruleIds}. */
    public int positionOf(String ruleId) {
        return rulePositions.get(ruleId);
    }

    public FeatureTable features() {
        return features;
    }

    public FactSlots slots() {
        return slots;
    }

    /** A zeroed facts object sized for this rule set. */
    public Facts newFacts() {
        return slots.newFacts();
    }
}
