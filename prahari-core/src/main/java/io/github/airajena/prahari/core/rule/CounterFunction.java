package io.github.airajena.prahari.core.rule;

import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.EntityType;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** Every counter function a rule may call (spec §14.2). */
enum CounterFunction {
    COUNT("count", RuleType.INTEGER, CounterKind.COUNT, Shape.SINGLE, false, false, false),
    SUM("sum", RuleType.MONEY, CounterKind.SUM, Shape.SINGLE, true, false, false),
    DISTINCT_PAYERS("distinct_payers", RuleType.INTEGER, CounterKind.DISTINCT, Shape.PAYEE_ONLY, false, false, false),
    SATURATED("saturated", RuleType.BOOLEAN, CounterKind.DISTINCT, Shape.PAYEE_ONLY, false, true, false),
    PAIR_COUNT("pair_count", RuleType.INTEGER, CounterKind.COUNT, Shape.PAIR, false, false, false),
    PAIR_SUM("pair_sum", RuleType.MONEY, CounterKind.SUM, Shape.PAIR, true, false, false),
    SUCCESS_SUM("success_sum", RuleType.MONEY, CounterKind.SUM, Shape.SINGLE, true, false, true),
    FAILED_COUNT("failed_count", RuleType.INTEGER, CounterKind.COUNT, Shape.SINGLE, false, false, true);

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

    final boolean v2;

    CounterFunction(
            String fnName,
            RuleType type,
            CounterKind kind,
            Shape shape,
            boolean amountOnly,
            boolean saturation,
            boolean v2) {
        this.fnName = fnName;
        this.type = type;
        this.kind = kind;
        this.shape = shape;
        this.amountOnly = amountOnly;
        this.saturation = saturation;
        this.v2 = v2;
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
            case SINGLE -> "(entity, window [, checkpoint])";
            case PAYEE_ONLY -> "(payee, window [, checkpoint])";
            case PAIR -> "(user, payee, window [, checkpoint])";
        };
    }

    int minArgs() {
        return shape == Shape.PAIR ? 3 : 2;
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
