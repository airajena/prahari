package io.github.airajena.prahari.bench.store;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.decision.ActiveRules;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.shard.CounterLayout;
import java.util.List;

/** Which counters there are and where their values go: entity after entity, each in the order of the layout. */
public final class Shape {

    private final CounterLayout layout;
    private final CounterSpec[][] specs = new CounterSpec[EntityType.values().length][];
    private final int[] offsets = new int[EntityType.values().length];
    private final EntityType[][] entities = new EntityType[Checkpoint.values().length][];
    private int size;

    public Shape(RuleSet rules) {
        ActiveRules active = new ActiveRules(rules);
        layout = active.layout();
        for (EntityType entity : EntityType.values()) {
            List<CounterSpec> own = layout.specsFor(entity);
            specs[entity.ordinal()] = own.toArray(new CounterSpec[0]);
            offsets[entity.ordinal()] = size;
            size += own.size();
        }
        for (Checkpoint checkpoint : Checkpoint.values()) {
            entities[checkpoint.ordinal()] = active.plan(checkpoint).entities().toArray(new EntityType[0]);
        }
    }

    CounterLayout layout() {
        return layout;
    }

    CounterSpec[] specs(EntityType entity) {
        return specs[entity.ordinal()];
    }

    /** Position of an entity's first value. */
    int offset(EntityType entity) {
        return offsets[entity.ordinal()];
    }

    /** The keys a request at this checkpoint uses. */
    EntityType[] entities(Checkpoint checkpoint) {
        return entities[checkpoint.ordinal()];
    }

    int size() {
        return size;
    }
}
