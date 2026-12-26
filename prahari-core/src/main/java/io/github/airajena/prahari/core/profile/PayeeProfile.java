package io.github.airajena.prahari.core.profile;

/** Slow-changing facts about a payee. */
public record PayeeProfile(long accountAgeDays, long distinctPayers30d, boolean merchant) {

    /** What rules see for a payee without a profile: brand new, not a merchant (FR-25). */
    public static final PayeeProfile MISSING = new PayeeProfile(0, 0, false);
}
