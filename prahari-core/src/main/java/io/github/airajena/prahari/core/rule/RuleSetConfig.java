package io.github.airajena.prahari.core.rule;

import java.time.Duration;
import java.util.Objects;

/**
 * Settings that travel with a rule set, so they change with a publish (FR-10).
 *
 * @param timeLimit how long a request may spend gathering facts before the fallback decision (FR-7)
 * @param fallbackThresholdPaise fallback is ALLOW up to this amount, REVIEW above it (FR-8)
 */
public record RuleSetConfig(Duration timeLimit, long fallbackThresholdPaise) {

    /** 20 ms and ₹2,000. */
    public static final RuleSetConfig DEFAULTS = new RuleSetConfig(Duration.ofMillis(20), 200_000);

    public RuleSetConfig {
        Objects.requireNonNull(timeLimit, "timeLimit");
        if (timeLimit.isNegative() || timeLimit.isZero()) {
            throw new IllegalArgumentException("timeLimit must be positive, was " + timeLimit);
        }
        if (fallbackThresholdPaise < 0) {
            throw new IllegalArgumentException("fallbackThresholdPaise must not be negative");
        }
    }
}
