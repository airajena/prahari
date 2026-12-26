package io.github.airajena.prahari.core.profile;

import java.util.Map;

/**
 * One complete, immutable load of all profiles, with its version (FR-24). A reload builds a new set
 * and swaps it in as a whole, so a decision never sees a mix (FR-23).
 */
public record ProfileSet(long version, Map<String, UserProfile> users, Map<String, PayeeProfile> payees) {

    public static final ProfileSet EMPTY = new ProfileSet(0, Map.of(), Map.of());

    public ProfileSet {
        users = Map.copyOf(users);
        payees = Map.copyOf(payees);
    }
}
