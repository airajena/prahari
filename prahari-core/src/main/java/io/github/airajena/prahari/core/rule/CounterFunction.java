package io.github.airajena.prahari.core.rule;

import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.EntityType;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** Every counter function a rule may call (spec §14.2). */
enum CounterFunction {
    COUNT("count", RuleType.INTEGER, CounterKind.COUNT, Shape.SINGLE, false, false, null),
    SUM("sum", RuleType.MONEY, CounterKind.SUM, Shape.SINGLE, true, false, null),
    DISTINCT_PAYERS("distinct_payers", RuleType.INTEGER, CounterKind.DISTINCT, Shape.PAYEE_ONLY, false, false, null),
    SATURATED("saturated", RuleType.BOOLEAN, CounterKind.DISTINCT, Shape.PAYEE_ONLY, false, true, null),
    PAIR_COUNT("pair_count", RuleType.INTEGER, CounterKind.COUNT, Shape.PAIR, false, false, null),
    PAIR_SUM("pair_sum", RuleType.MONEY, CounterKind.SUM, Shape.PAIR, true, false, null),
    SUCCESS_SUM("success_sum", RuleType.MONEY, CounterKind.SUM, Shape.SINGLE, false, false, EventType.SUCCESS),
    FAILED_COUNT("failed_count", RuleType.INTEGER, CounterKind.COUNT, Shape.SINGLE, false, false, EventType.FAILED),
    CHARGEBACK_COUNT(
            "chargeback_count", RuleType.INTEGER, CounterKind.COUNT, Shape.SINGLE, false, false, EventType.CHARGEBACK);

    /** Which entity arguments a function takes. */
    enum Shape {
        /** {@code (user|device|payee, window [, checkpoint])} */
        SINGLE,
        /** {@code (payee, window [, checkpoint])} */
        PAYEE_ONLY,
        /** {@code (user, payee, window [, checkpoint])} */
        PAIR
    }

    final String fnName;
    final RuleType type;
    final CounterKind kind;
    final Shape shape;
    /** Reads amounts, so ADD_PAYEE (which has none) is not allowed. */
    final boolean amountOnly;
    /** Reads the saturation flag of the distinct counter instead of its value. */
    final boolean saturation;

    /** The outcomes it counts, or {@code null} if it counts the requests at a checkpoint. */
    final EventType outcome;

    CounterFunction(
            String fnName,
            RuleType type,
            CounterKind kind,
            Shape shape,
            boolean amountOnly,
            boolean saturation,
            EventType outcome) {
        this.fnName = fnName;
        this.type = type;
        this.kind = kind;
        this.shape = shape;
        this.amountOnly = amountOnly;
        this.saturation = saturation;
        this.outcome = outcome;
    }

    Set<EntityType> entities() {
        return switch (shape) {
            case SINGLE -> EnumSet.of(EntityType.USER, EntityType.DEVICE, EntityType.PAYEE);
            case PAYEE_ONLY -> EnumSet.of(EntityType.PAYEE);
            case PAIR -> EnumSet.of(EntityType.PAIR);
        };
    }

    String signature() {
        return switch (shape) {
            case SINGLE -> outcome == null ? "(entity, window [, checkpoint])" : "(entity, window)";
            case PAYEE_ONLY -> "(payee, window [, checkpoint])";
            case PAIR -> "(user, payee, window [, checkpoint])";
        };
    }

    int minArgs() {
        return shape == Shape.PAIR ? 3 : 2;
    }

    int maxArgs() {
        return outcome == null ? minArgs() + 1 : minArgs();
    }

    static CounterFunction byName(String name) {
        for (CounterFunction f : values()) {
            if (f.fnName.equals(name)) {
                return f;
            }
        }
        return null;
    }

    static List<String> names() {
        return Arrays.stream(values()).map(f -> f.fnName).toList();
    }
}
