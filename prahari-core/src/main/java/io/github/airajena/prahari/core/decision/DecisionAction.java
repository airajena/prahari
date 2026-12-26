package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.rule.RuleAction;

/** What the caller should do (FR-1), from least to most strict. */
public enum DecisionAction {
    ALLOW(1),
    CHALLENGE(2),
    REVIEW(3),
    BLOCK(4);

    private final byte code;

    DecisionAction(int code) {
        this.code = (byte) code;
    }

    /** The number stored in the journal. Must never change. */
    public byte code() {
        return code;
    }

    static DecisionAction of(RuleAction action) {
        return switch (action) {
            case CHALLENGE -> CHALLENGE;
            case REVIEW -> REVIEW;
            case BLOCK -> BLOCK;
        };
    }
}
