package io.github.airajena.prahari.sim;

import static io.github.airajena.prahari.core.Checkpoint.ADD_PAYEE;
import static io.github.airajena.prahari.core.Checkpoint.PAYMENT;
import static io.github.airajena.prahari.core.rule.RuleAction.BLOCK;
import static io.github.airajena.prahari.core.rule.RuleAction.CHALLENGE;
import static io.github.airajena.prahari.core.rule.RuleAction.REVIEW;
import static io.github.airajena.prahari.core.rule.RuleMode.LIVE;
import static io.github.airajena.prahari.core.rule.RuleMode.SHADOW;

import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import io.github.airajena.prahari.core.rule.RuleSetException;
import java.util.List;

/** The Version 1 example rules of the rule language spec (04 §13): at least one per fraud scenario. */
public final class StandardRules {

    public static final List<RuleDefinition> DEFINITIONS = List.of(
            new RuleDefinition(
                    "ATO_NEW_DEVICE_BIG_AMOUNT",
                    PAYMENT,
                    "device.is_new && txn.amount > 10000",
                    CHALLENGE,
                    LIVE,
                    "Payment over ₹10,000 from a device that is new for this user."),
            new RuleDefinition(
                    "ATO_NEW_DEVICE_NEW_PAYEE_BURST",
                    PAYMENT,
                    "device.is_new && payee.is_new && count(device, 1h) >= 3",
                    BLOCK,
                    SHADOW,
                    "New device, new payee, and the device already tried 3+ payments this hour."),
            new RuleDefinition(
                    "ATO_FAR_ABOVE_NORMAL",
                    PAYMENT,
                    "profile.user.txn_count_30d >= 5 && txn.amount > 1.5 * profile.user.max_amount_30d"
                            + " && device.is_new",
                    REVIEW,
                    LIVE,
                    "From a new device, 50% more than the user's biggest payment in 30 days."),
            new RuleDefinition(
                    "MULE_MANY_PAYERS",
                    PAYMENT,
                    "distinct_payers(payee, 1h) >= 20 && !saturated(payee, 1h)"
                            + " && !profile.payee.is_merchant && profile.payee.account_age_days < 30",
                    REVIEW,
                    LIVE,
                    "A young, non-merchant payee paid by 20+ different people in an hour."),
            new RuleDefinition(
                    "MULE_NEW_PAYEE_BIG_INFLOW",
                    PAYMENT,
                    "profile.payee.account_age_days < 7 && profile.payee.distinct_payers_30d < 5"
                            + " && sum(payee, 1h) + txn.amount > 200000",
                    REVIEW,
                    SHADOW,
                    "A week-old, normally quiet payee receiving over ₹2 lakh in an hour."),
            new RuleDefinition(
                    "CARD_TEST_TINY_BURST_USER",
                    PAYMENT,
                    "txn.amount <= 10 && count(user, 1m) >= 5",
                    BLOCK,
                    LIVE,
                    "A tiny payment after 5+ attempts by the same user in the last minute."),
            new RuleDefinition(
                    "CARD_TEST_DEVICE_SPRAY",
                    PAYMENT,
                    "count(device, 1h) >= 30 && sum(device, 1h) / count(device, 1h) < 50",
                    CHALLENGE,
                    LIVE,
                    "One device made 30+ attempts this hour, averaging under ₹50 each."),
            new RuleDefinition(
                    "CARD_TEST_PROBE_AMOUNTS",
                    PAYMENT,
                    "txn.amount in [1, 2, 5, 10] && count(user, 1h) >= 3",
                    CHALLENGE,
                    SHADOW,
                    "Typical probe amounts (₹1, ₹2, ₹5, ₹10) after 3+ attempts this hour."),
            new RuleDefinition(
                    "ADD_PAYEE_SPREE",
                    ADD_PAYEE,
                    "count(user, 1h) >= 5",
                    CHALLENGE,
                    LIVE,
                    "Adding a 6th (or later) payee within one hour."),
            new RuleDefinition(
                    "SPREE_THEN_BIG_PAYMENT",
                    PAYMENT,
                    "count(user, 24h, ADD_PAYEE) >= 3 && payee.is_new && pair_count(user, payee, 24h) == 0"
                            + " && txn.amount > 20000",
                    REVIEW,
                    LIVE,
                    "After adding 3+ payees today, a first big payment to a new one."));

    private StandardRules() {}

    public static RuleSet compile(long version) {
        try {
            return RuleSet.compile(version, RuleSetConfig.DEFAULTS, DEFINITIONS);
        } catch (RuleSetException e) {
            throw new IllegalStateException(e);
        }
    }
}
