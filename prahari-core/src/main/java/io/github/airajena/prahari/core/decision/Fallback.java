package io.github.airajena.prahari.core.decision;

/** Why a decision was made without running the rules, if it was. */
public enum Fallback {
    /** Not a fallback: the rules ran. */
    NONE(0),
    /** A shard did not answer within the time limit (FR-7). */
    FALLBACK_TIMEOUT(1),
    /** The engine could not take the work: the journal or a shard was full or broken (FR-9). */
    FALLBACK_OVERLOAD(2);

    private final byte code;

    Fallback(int code) {
        this.code = (byte) code;
    }

    /** The number stored in the journal. Must never change. */
    public byte code() {
        return code;
    }
}
