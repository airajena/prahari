package io.github.airajena.prahari.core.rule;

import io.github.airajena.prahari.core.counter.CounterSpec;
import java.util.List;

/**
 * What a request at one checkpoint needs (spec §9.5).
 *
 * @param read counters the rules at this checkpoint read, whatever checkpoint they count
 * @param add counters of this checkpoint that any active rule reads, at any checkpoint. A request
 *     here must feed them even if no rule here reads them, or a rule elsewhere would never fire.
 * @param profileFields profile fields the rules at this checkpoint read
 * @param requestFields request fields the rules at this checkpoint read
 */
public record CheckpointPlan(
        List<CounterSpec> read,
        List<CounterSpec> add,
        List<FeatureField> profileFields,
        List<FeatureField> requestFields) {

    public CheckpointPlan {
        read = List.copyOf(read);
        add = List.copyOf(add);
        profileFields = List.copyOf(profileFields);
        requestFields = List.copyOf(requestFields);
    }
}
