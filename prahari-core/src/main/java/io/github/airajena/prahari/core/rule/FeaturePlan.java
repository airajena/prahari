package io.github.airajena.prahari.core.rule;

import io.github.airajena.prahari.core.counter.CounterSpec;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Exactly the facts one rule reads (FR-29, spec §9.5): the counters to keep, the profile fields to
 * load and the request fields it looks at. {@code distinct_payers} and {@code saturated} on the
 * same payee, window and checkpoint are one counter. Lists are sorted, so the plan is stable.
 */
public record FeaturePlan(
        List<CounterSpec> counters, List<FeatureField> profileFields, List<FeatureField> requestFields) {

    /** Orders counters by entity, kind, window, then checkpoint. */
    public static final Comparator<CounterSpec> COUNTER_ORDER = Comparator.comparing(CounterSpec::entity)
            .thenComparing(CounterSpec::kind)
            .thenComparing(CounterSpec::window)
            .thenComparing(CounterSpec::checkpoint);

    public FeaturePlan {
        counters = List.copyOf(counters);
        profileFields = List.copyOf(profileFields);
        requestFields = List.copyOf(requestFields);
    }

    static FeaturePlan of(Collection<Fact> facts) {
        List<CounterSpec> counters = facts.stream()
                .map(f -> switch (f) {
                    case Fact.Counter c -> c.spec();
                    case Fact.Saturated s -> s.spec();
                    case Fact.Field ignored -> null;
                })
                .filter(java.util.Objects::nonNull)
                .distinct()
                .sorted(COUNTER_ORDER)
                .toList();
        return new FeaturePlan(
                counters, fields(facts, FeatureField.Source.PROFILE), fields(facts, FeatureField.Source.REQUEST));
    }

    private static List<FeatureField> fields(Collection<Fact> facts, FeatureField.Source source) {
        return facts.stream()
                .filter(f -> f instanceof Fact.Field field && field.field().source() == source)
                .map(f -> ((Fact.Field) f).field())
                .distinct()
                .sorted()
                .toList();
    }

    @Override
    public String toString() {
        return "counters=" + counters + " profile=" + names(profileFields) + " request=" + names(requestFields);
    }

    private static String names(List<FeatureField> fields) {
        return fields.stream().map(FeatureField::fieldName).collect(Collectors.joining(", ", "[", "]"));
    }
}
