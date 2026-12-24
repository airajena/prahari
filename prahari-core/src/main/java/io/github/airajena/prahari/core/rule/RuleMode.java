package io.github.airajena.prahari.core.rule;

/** A rule's lifecycle state (FR-31). Only {@code SHADOW} and {@code LIVE} rules run. */
public enum RuleMode {
    DRAFT,
    SHADOW,
    LIVE,
    DISABLED;

    public boolean isActive() {
        return this == SHADOW || this == LIVE;
    }
}
