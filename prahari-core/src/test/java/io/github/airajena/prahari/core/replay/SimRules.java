package io.github.airajena.prahari.core.replay;

import static io.github.airajena.prahari.core.decision.Engines.live;
import static io.github.airajena.prahari.core.decision.Engines.rule;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.profile.PayeeProfile;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.profile.UserProfile;
import io.github.airajena.prahari.core.rule.Rollout;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleGenerator;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import io.github.airajena.prahari.core.rule.RuleSetException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Rule sets and profiles for simulated runs. */
final class SimRules {

    static final int USERS = 12;
    static final int PAYEES = 6;
    static final int VERSIONS = 5;

    /** Matches only if a decision mixed two profile versions: see {@link #profiles}. */
    static final String MIXED_PROFILES = "MIXED_PROFILES";

    private static final RuleSetConfig CONFIG = new RuleSetConfig(Duration.ofMillis(20), 200_000);

    private static final List<RuleDefinition> FRAUD = List.of(
            live(MIXED_PROFILES, "profile.user.account_age_days != profile.payee.account_age_days", RuleAction.BLOCK),
            live("BIG_NEW_DEVICE", "device.is_new && txn.amount > 10000", RuleAction.CHALLENGE)
                    .with(new Rollout(50, null)),
            live(
                    "MANY_PAYERS",
                    "distinct_payers(payee, 1h) >= 5 && !saturated(payee, 1h) && pair_count(user, payee, 1h) == 0",
                    RuleAction.REVIEW),
            live("TINY_BURST", "txn.amount <= 10 && count(user, 1m) >= 3", RuleAction.BLOCK)
                    .with(new Rollout(100, "!device.is_new")),
            live(
                    "DEVICE_SPRAY",
                    "count(device, 1h) >= 10 && sum(device, 1h) / count(device, 1h) < 5000",
                    RuleAction.CHALLENGE),
            rule(
                    "PAIR_DAILY",
                    Checkpoint.PAYMENT,
                    "pair_sum(user, payee, 24h) + txn.amount > 100000",
                    RuleAction.REVIEW,
                    RuleMode.SHADOW),
            live("KEEPS_FAILING", "failed_count(user, 1h) >= 3 && failed_count(device, 1m) >= 1", RuleAction.CHALLENGE),
            live("CHARGED_BACK", "chargeback_count(payee, 24h) >= 4 && !payee.blocklisted", RuleAction.REVIEW),
            live("NEVER_PAID", "success_sum(payee, 24h) == 0 && sum(payee, 24h) > 100000", RuleAction.REVIEW),
            live("KNOWN_BAD_DEVICE", "device.blocklisted", RuleAction.BLOCK),
            rule("PAYEE_SPREE", Checkpoint.ADD_PAYEE, "count(user, 1h) >= 5", RuleAction.CHALLENGE, RuleMode.LIVE));

    private SimRules() {}

    /** The counters that every version keeps. */
    static List<CounterSpec> alwaysKept() {
        try {
            return RuleSet.compile(1, CONFIG, FRAUD).counterLayout().specs();
        } catch (RuleSetException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Versions 1 to 5: always the fraud rules, plus a changing choice of random ones. So counters come,
     * go, and sometimes come back.
     */
    static List<RuleSet> versions(Random random) {
        List<RuleDefinition> pool = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            pool.add(rule(
                            "RANDOM_" + i,
                            Checkpoint.PAYMENT,
                            new RuleGenerator(random).bool(3),
                            RuleAction.values()[random.nextInt(RuleAction.values().length)],
                            random.nextInt(3) == 0 ? RuleMode.SHADOW : RuleMode.LIVE)
                    .with(new Rollout(25 * i, null)));
        }
        List<RuleSet> versions = new ArrayList<>();
        while (versions.size() < VERSIONS) {
            List<RuleDefinition> chosen = new ArrayList<>(FRAUD);
            pool.stream().filter(r -> random.nextInt(5) < 3).forEach(chosen::add);
            try {
                versions.add(RuleSet.compile(versions.size() + 1, CONFIG, chosen));
            } catch (RuleSetException e) {
                throw new AssertionError("generated rules must compile", e);
            }
        }
        return versions;
    }

    /** Every account age is the version number, so facts from two versions are easy to spot. */
    static ProfileSet profiles(long version) {
        Map<String, UserProfile> users = new HashMap<>();
        for (int i = 0; i < USERS; i++) {
            users.put("U" + i, new UserProfile((int) version, 25, 60_000, 500_000));
        }
        Map<String, PayeeProfile> payees = new HashMap<>();
        for (int i = 0; i < PAYEES; i++) {
            payees.put("P" + i, new PayeeProfile((int) version, 3, i % 2 == 0));
        }
        return new ProfileSet(version, users, payees);
    }
}
