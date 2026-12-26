package io.github.airajena.prahari.core.journal;

/**
 * One fact as the rules saw it, before the request itself was counted.
 *
 * @param featureId position in the rule set's {@link io.github.airajena.prahari.core.rule.FeatureTable}
 * @param value the number; 0 or 1 for {@code BOOL}
 * @param saturated only for {@code DISTINCT}: the counter had hit its cap
 * @param defaulted the profile was missing, so this is the default value (FR-25)
 */
public record JournaledFact(int featureId, Type type, long value, boolean saturated, boolean defaulted) {

    public enum Type {
        LONG(1),
        BOOL(2),
        // 3 is reserved for strings
        DISTINCT(4);

        private final byte code;

        Type(int code) {
            this.code = (byte) code;
        }

        byte code() {
            return code;
        }
    }
}
