package io.github.airajena.prahari.core.rule;

/** The types of the rule language (spec §5.1). */
public enum RuleType {
    /** An amount of money, stored as a whole number of paise in a {@code long}. */
    MONEY("Money"),
    INTEGER("Integer"),
    BOOLEAN("Boolean"),
    STRING("String");

    private final String label;

    RuleType(String label) {
        this.label = label;
    }

    /** The name used in error messages. */
    public String label() {
        return label;
    }

    boolean isNumeric() {
        return this == MONEY || this == INTEGER;
    }
}
