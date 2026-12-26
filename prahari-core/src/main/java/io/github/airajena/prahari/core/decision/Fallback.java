package io.github.airajena.prahari.core.decision;

/** Why a decision was made without running the rules, if it was. */
public enum Fallback {
    /** Not a fallback: the rules ran. */
    NONE,
    /** A shard did not answer within the time limit (FR-7). */
    FALLBACK_TIMEOUT,
    /** The engine could not take the work: the journal or a shard was full or broken (FR-9). */
    FALLBACK_OVERLOAD
}
