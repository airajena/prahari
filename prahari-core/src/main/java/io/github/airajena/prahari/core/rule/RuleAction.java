package io.github.airajena.prahari.core.rule;

/**
 * What happens when a rule matches. Declared from least to most strict: when several live rules
 * match, the strictest action wins (FR-3). {@code ALLOW} is not a rule action because it could
 * never change a decision (spec §12.1).
 */
public enum RuleAction {
    CHALLENGE,
    REVIEW,
    BLOCK
}
