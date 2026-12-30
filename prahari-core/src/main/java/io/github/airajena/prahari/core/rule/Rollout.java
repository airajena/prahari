package io.github.airajena.prahari.core.rule;

import com.dynatrace.hash4j.hashing.Hasher64;
import com.dynatrace.hash4j.hashing.Hashing;
import java.nio.charset.StandardCharsets;

/**
 * Whom a {@code LIVE} rule is live for (design doc §14.1).
 *
 * @param percent the share of payers, 0 to 100, for whom a match counts. For everyone else the rule is
 *     watched as if it were in shadow mode. A {@code SHADOW} rule is never live, whatever this says
 * @param segment a condition over request fields only, or {@code null}. Where it is false the rule does not
 *     run at all, not even in shadow
 */
public record Rollout(int percent, String segment) {

    public static final Rollout EVERYONE = new Rollout(100, null);

    private static final Hasher64 XXH3 = Hashing.xxh3_64();

    public Rollout {
        if (percent < 0 || percent > 100) {
            throw new IllegalArgumentException("percent must be 0 to 100, not " + percent);
        }
    }

    /** Whether a match of a {@code LIVE} rule counts for this payer. */
    public boolean isLiveFor(String ruleId, String userId) {
        return percent == 100 || bucket(ruleId, userId) < percent;
    }

    /**
     * A number from 0 to 99 that is always the same for one payer and one rule. So a higher percentage only
     * adds payers, and two rules at 10% do not hit the same tenth of them.
     *
     * <p>A replay works out again who was in, so this function must never change.
     */
    static int bucket(String ruleId, String userId) {
        // A rule ID never contains a zero byte, so no two pairs give the same input.
        byte[] input = (ruleId + '\0' + userId).getBytes(StandardCharsets.UTF_8);
        return (int) Long.remainderUnsigned(XXH3.hashBytesToLong(input), 100);
    }
}
