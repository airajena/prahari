package io.github.airajena.prahari.core.counter;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.EventType;
import java.util.Objects;

/**
 * One counter as the rule compiler names it: entity, kind, window and the type of the events that
 * it counts. For example {@code count(user, 24h, ADD_PAYEE)} is "payees added by this user in the
 * last 24 hours".
 */
public record CounterSpec(EntityType entity, CounterKind kind, Window window, EventType event) {

    public CounterSpec {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(window, "window");
        Objects.requireNonNull(event, "event");
        if (kind == CounterKind.DISTINCT && entity != EntityType.PAYEE) {
            throw new IllegalArgumentException("distinct counters are only kept for payees, not " + entity);
        }
    }

    /** A counter of the requests at a checkpoint. */
    public CounterSpec(EntityType entity, CounterKind kind, Window window, Checkpoint checkpoint) {
        this(entity, kind, window, checkpoint.eventType());
    }

    /** The function that reads it in a rule, such as {@code pair_count}. */
    public String function() {
        if (event.isOutcome()) {
            return event.name().toLowerCase(java.util.Locale.ROOT) + "_"
                    + kind.name().toLowerCase(java.util.Locale.ROOT);
        }
        if (kind == CounterKind.DISTINCT) {
            return "distinct_payers";
        }
        return (entity == EntityType.PAIR ? "pair_" : "") + kind.name().toLowerCase(java.util.Locale.ROOT);
    }

    /** As it is written in a rule, without the checkpoint. */
    public String ruleText() {
        String key = entity == EntityType.PAIR ? "user, payee" : entity.name().toLowerCase(java.util.Locale.ROOT);
        return function() + "(" + key + ", " + window.label() + ")";
    }

    @Override
    public String toString() {
        return kind.name().toLowerCase(java.util.Locale.ROOT) + "("
                + entity.name().toLowerCase(java.util.Locale.ROOT) + ", " + window.label() + ", " + event + ")";
    }
}
