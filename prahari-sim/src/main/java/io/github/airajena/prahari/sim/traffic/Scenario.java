package io.github.airajena.prahari.sim.traffic;

/** Why a request exists. Only the label file knows this (10 §6 and §7). */
public enum Scenario {
    HONEST(false, ""),
    SALARY_DAY(false, ""),
    FESTIVAL(false, ""),
    NEW_PHONE(false, ""),
    SMALL_SHOP(false, "small_shop"),
    ACCOUNT_TAKEOVER(true, "ato"),
    MONEY_MULE(true, "mule"),
    CARD_TESTING(true, "card_testing"),
    PAYEE_ADD_SPREE(true, "payee_spree");

    private final boolean fraud;
    private final String mixKey;

    Scenario(boolean fraud, String mixKey) {
        this.fraud = fraud;
        this.mixKey = mixKey;
    }

    public boolean isFraud() {
        return fraud;
    }

    /** Its name in {@code --mix}, or empty if the honest model decides how often it happens. */
    public String mixKey() {
        return mixKey;
    }
}
