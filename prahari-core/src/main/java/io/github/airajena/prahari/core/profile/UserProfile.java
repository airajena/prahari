package io.github.airajena.prahari.core.profile;

/** Slow-changing facts about a payer. Amounts in paise. */
public record UserProfile(long accountAgeDays, long txnCount30d, long avgAmount30dPaise, long maxAmount30dPaise) {

    /** What rules see for a user without a profile: brand new, no history (FR-25). */
    public static final UserProfile MISSING = new UserProfile(0, 0, 0, 0);
}
