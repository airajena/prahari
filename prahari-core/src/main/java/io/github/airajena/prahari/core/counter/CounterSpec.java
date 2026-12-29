package io.github.airajena.prahari.core.counter;

import io.github.airajena.prahari.core.Checkpoint;
import java.util.Objects;

/**
 * One counter as the rule compiler names it: entity, kind, window and the checkpoint whose events
 * it counts. For example {@code count(user, 24h, ADD_PAYEE)} is "payees added by this user in the
 * last 24 hours".
 */
public record CounterSpec(EntityType entity, CounterKind kind, Window window, Checkpoint checkpoint) {

    public CounterSpec {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(window, "window");
        Objects.requireNonNull(checkpoint, "checkpoint");
        if (kind == CounterKind.DISTINCT && entity != EntityType.PAYEE) {
            throw new IllegalArgumentException("distinct counters are only kept for payees, not " + entity);
        }
    }

    /** The function that reads it in a rule, such as {@code pair_count}. */
    public String function() {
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
                + entity.name().toLowerCase(java.util.Locale.ROOT) + ", " + window.label() + ", " + checkpoint + ")";
    }
}
