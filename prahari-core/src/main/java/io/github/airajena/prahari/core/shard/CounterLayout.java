package io.github.airajena.prahari.core.shard;

import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.EntityType;
import java.util.HashSet;
import java.util.List;

/**
 * The counters every shard keeps. Each shard builds one counter table per entity type that has at
 * least one spec; values in a reply follow the order of {@link #specsFor} for that entity.
 */
public record CounterLayout(List<CounterSpec> specs) {

    public CounterLayout {
        specs = List.copyOf(specs);
        if (new HashSet<>(specs).size() != specs.size()) {
            throw new IllegalArgumentException("duplicate counter spec in " + specs);
        }
    }

    public List<CounterSpec> specsFor(EntityType entity) {
        return specs.stream().filter(s -> s.entity() == entity).toList();
    }

    /** The most specs any one entity has: the size a request's per-key value array must have. */
    public int maxSpecsPerEntity() {
        int max = 0;
        for (EntityType entity : EntityType.values()) {
            max = Math.max(max, specsFor(entity).size());
        }
        return max;
    }
}
