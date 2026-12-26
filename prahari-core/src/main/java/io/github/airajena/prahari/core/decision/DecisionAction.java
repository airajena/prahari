package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.rule.RuleAction;

/** What the caller should do (FR-1), from least to most strict. */
public enum DecisionAction {
    ALLOW,
    CHALLENGE,
    REVIEW,
    BLOCK;

    static DecisionAction of(RuleAction action) {
        return switch (action) {
            case CHALLENGE -> CHALLENGE;
            case REVIEW -> REVIEW;
            case BLOCK -> BLOCK;
        };
    }
}
