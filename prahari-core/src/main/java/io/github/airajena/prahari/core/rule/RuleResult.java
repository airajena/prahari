package io.github.airajena.prahari.core.rule;

/**
 * The outcome of evaluating one rule (spec §8.4). {@code ERROR} means run-time overflow or division
 * by zero; it counts as no match but is recorded separately.
 */
public enum RuleResult {
    MATCH,
    NO_MATCH,
    ERROR
}
