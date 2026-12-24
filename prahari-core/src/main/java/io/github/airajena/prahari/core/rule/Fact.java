package io.github.airajena.prahari.core.rule;

import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.CounterSpec;
import java.util.Locale;

/** One value a compiled rule reads from {@link Facts}: a field, a counter, or a counter's saturation flag. */
public sealed interface Fact {

    RuleType type();

    /** A readable name, such as {@code txn.amount} or {@code count(device, 1h, PAYMENT)}. */
    String name();

    record Field(FeatureField field) implements Fact {
        @Override
        public RuleType type() {
            return field.type();
        }

        @Override
        public String name() {
            return field.fieldName();
        }
    }

    /** The value of a counter before the current event (FR-17). */
    record Counter(CounterSpec spec) implements Fact {
        @Override
        public RuleType type() {
            return spec.kind() == CounterKind.SUM ? RuleType.MONEY : RuleType.INTEGER;
        }

        @Override
        public String name() {
            return spec.toString();
        }
    }

    /** Whether a distinct counter hit its cap (FR-21). Shares the counter with {@link Counter}. */
    record Saturated(CounterSpec spec) implements Fact {
        @Override
        public RuleType type() {
            return RuleType.BOOLEAN;
        }

        @Override
        public String name() {
            return "saturated(" + spec.entity().name().toLowerCase(Locale.ROOT) + ", "
                    + spec.window().label() + ", " + spec.checkpoint() + ")";
        }
    }
}
