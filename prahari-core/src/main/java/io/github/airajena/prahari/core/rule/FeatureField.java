package io.github.airajena.prahari.core.rule;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Every field a rule may read (spec §14.1): request fields sent by the caller and profile fields
 * loaded from Postgres. This enum is the single list; the name resolver is built from it.
 */
public enum FeatureField {
    TXN_AMOUNT("txn.amount", RuleType.MONEY, Source.REQUEST, true, false),
    TXN_MERCHANT_CATEGORY("txn.merchant_category", RuleType.STRING, Source.REQUEST, true, false),
    DEVICE_IS_NEW("device.is_new", RuleType.BOOLEAN, Source.REQUEST, false, false),
    PAYEE_IS_NEW("payee.is_new", RuleType.BOOLEAN, Source.REQUEST, false, false),
    PROFILE_USER_EXISTS("profile.user.exists", RuleType.BOOLEAN, Source.PROFILE, false, false),
    PROFILE_USER_ACCOUNT_AGE_DAYS("profile.user.account_age_days", RuleType.INTEGER, Source.PROFILE, false, false),
    PROFILE_USER_TXN_COUNT_30D("profile.user.txn_count_30d", RuleType.INTEGER, Source.PROFILE, false, false),
    PROFILE_USER_AVG_AMOUNT_30D("profile.user.avg_amount_30d", RuleType.MONEY, Source.PROFILE, false, false),
    PROFILE_USER_MAX_AMOUNT_30D("profile.user.max_amount_30d", RuleType.MONEY, Source.PROFILE, false, false),
    PROFILE_PAYEE_EXISTS("profile.payee.exists", RuleType.BOOLEAN, Source.PROFILE, false, false),
    PROFILE_PAYEE_ACCOUNT_AGE_DAYS("profile.payee.account_age_days", RuleType.INTEGER, Source.PROFILE, false, false),
    PROFILE_PAYEE_DISTINCT_PAYERS_30D(
            "profile.payee.distinct_payers_30d", RuleType.INTEGER, Source.PROFILE, false, false),
    PROFILE_PAYEE_IS_MERCHANT("profile.payee.is_merchant", RuleType.BOOLEAN, Source.PROFILE, false, false),
    DEVICE_BLOCKLISTED("device.blocklisted", RuleType.BOOLEAN, Source.REQUEST, false, true),
    PAYEE_BLOCKLISTED("payee.blocklisted", RuleType.BOOLEAN, Source.REQUEST, false, true);

    /** Where a field's value comes from. */
    public enum Source {
        REQUEST,
        PROFILE
    }

    private static final Map<String, FeatureField> BY_NAME =
            Arrays.stream(values()).collect(Collectors.toUnmodifiableMap(FeatureField::fieldName, Function.identity()));

    private final String fieldName;
    private final RuleType type;
    private final Source source;
    private final boolean paymentOnly;
    private final boolean v2;

    FeatureField(String fieldName, RuleType type, Source source, boolean paymentOnly, boolean v2) {
        this.fieldName = fieldName;
        this.type = type;
        this.source = source;
        this.paymentOnly = paymentOnly;
        this.v2 = v2;
    }

    /** The name written in rules, such as {@code txn.amount}. */
    public String fieldName() {
        return fieldName;
    }

    public RuleType type() {
        return type;
    }

    public Source source() {
        return source;
    }

    /** {@code true} for fields that exist only at the PAYMENT checkpoint (an added payee has no amount). */
    public boolean paymentOnly() {
        return paymentOnly;
    }

    /** {@code true} for V2 fields, which are not available yet. */
    public boolean v2() {
        return v2;
    }

    static FeatureField byName(String name) {
        return BY_NAME.get(name);
    }

    static List<String> names() {
        return Arrays.stream(values()).map(FeatureField::fieldName).toList();
    }
}
