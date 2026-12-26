package io.github.airajena.prahari.sim;

import static io.github.airajena.prahari.core.Checkpoint.ADD_PAYEE;
import static io.github.airajena.prahari.core.Checkpoint.PAYMENT;
import static io.github.airajena.prahari.core.rule.RuleAction.BLOCK;
import static io.github.airajena.prahari.core.rule.RuleAction.CHALLENGE;
import static io.github.airajena.prahari.core.rule.RuleAction.REVIEW;
import static io.github.airajena.prahari.core.rule.RuleMode.LIVE;
import static io.github.airajena.prahari.core.rule.RuleMode.SHADOW;

import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.profile.PayeeProfile;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.profile.UserProfile;
import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import io.github.airajena.prahari.core.rule.RuleSetException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Rules, profiles and made-up requests for the demos and benchmarks. The real simulator comes in M7. */
public final class SampleTraffic {

    private static final int USERS = 20_000;
    private static final int PAYEES = 5_000;

    private SampleTraffic() {}

    /** One or two rules per fraud scenario, from the rule language spec §13. */
    public static RuleSet rules() {
        try {
            return RuleSet.compile(
                    1,
                    RuleSetConfig.DEFAULTS,
                    List.of(
                            new RuleDefinition(
                                    "ATO_NEW_DEVICE_BIG_AMOUNT",
                                    PAYMENT,
                                    "device.is_new && txn.amount > 10000",
                                    CHALLENGE,
                                    LIVE,
                                    "Payment over ₹10,000 from a device this user has never used."),
                            new RuleDefinition(
                                    "MULE_MANY_PAYERS",
                                    PAYMENT,
                                    "distinct_payers(payee, 1h) >= 20 && !saturated(payee, 1h)"
                                            + " && !profile.payee.is_merchant && profile.payee.account_age_days < 30",
                                    REVIEW,
                                    LIVE,
                                    "A young, non-merchant payee paid by 20+ different people in an hour."),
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
                                    "PAIR_DAILY_TOTAL",
                                    PAYMENT,
                                    "pair_sum(user, payee, 24h) + txn.amount > 100000",
                                    REVIEW,
                                    SHADOW,
                                    "Over ₹1 lakh from one user to one payee in a day."),
                            new RuleDefinition(
                                    "ADD_PAYEE_SPREE",
                                    ADD_PAYEE,
                                    "count(user, 1h) >= 5",
                                    CHALLENGE,
                                    LIVE,
                                    "Adding a 6th (or later) payee within one hour.")));
        } catch (RuleSetException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Payees below 20 are young personal accounts; the rest are established merchants. */
    public static ProfileSet profiles() {
        Map<String, UserProfile> users = new HashMap<>();
        for (int i = 0; i < USERS; i++) {
            users.put("U" + i, new UserProfile(400, 25, 60_000, 500_000));
        }
        Map<String, PayeeProfile> payees = new HashMap<>();
        for (int i = 0; i < PAYEES; i++) {
            payees.put("P" + i, i < 20 ? new PayeeProfile(5, 3, false) : new PayeeProfile(700, 900, true));
        }
        return new ProfileSet(1, users, payees);
    }

    /** Mostly ordinary payments, with a little of each fraud scenario mixed in. */
    public static DecisionRequest[] traffic(Random random, String prefix, int n) {
        DecisionRequest[] out = new DecisionRequest[n];
        for (int i = 0; i < n; i++) {
            String id = prefix + "-" + i;
            int kind = random.nextInt(1_000);
            String user = "U" + random.nextInt(USERS);
            String payee = "P" + (20 + random.nextInt(PAYEES - 20));
            long paise = 100L * (20 + random.nextInt(3_000));
            if (kind < 5) { // account takeover
                out[i] = payment(id, user, "NEW-" + i, payee, 2_500_000, true);
            } else if (kind < 12) { // many people paying one mule
                out[i] = payment(id, user, "D-" + user, "P" + random.nextInt(20), paise, false);
            } else if (kind < 17) { // card testing from a few accounts and one device
                out[i] = payment(id, "TESTER" + random.nextInt(3), "D-TESTER", payee, 200, false);
            } else if (kind < 20) { // adding many payees
                out[i] = addPayee(id, "SPREE" + random.nextInt(5), payee);
            } else if (kind < 60) {
                out[i] = addPayee(id, user, payee);
            } else {
                out[i] = payment(id, user, "D-" + user, payee, paise, false);
            }
        }
        return out;
    }

    private static DecisionRequest payment(
            String id, String user, String device, String payee, long paise, boolean newDevice) {
        return new DecisionRequest(id, PAYMENT, user, device, payee, paise, "", newDevice, false);
    }

    private static DecisionRequest addPayee(String id, String user, String payee) {
        return new DecisionRequest(id, ADD_PAYEE, user, "D-" + user, payee, 0, "", false, true);
    }
}
