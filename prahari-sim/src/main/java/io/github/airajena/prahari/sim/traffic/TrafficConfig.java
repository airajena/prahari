package io.github.airajena.prahari.sim.traffic;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/**
 * Everything that decides what traffic is made. The same values always give the same requests and labels
 * (FR-51).
 *
 * @param rate requests per second, or {@link #NATURAL} for as many as the users would really make
 * @param mix percent of all requests per scenario that has a {@link Scenario#mixKey}
 * @param newPhonePercentPerDay users who switch to a new phone on a given day
 * @param salaryDay day of the run on which salaries arrive, from 1, or 0 for none
 * @param festivalDay day of the run with a festival, from 1, or 0 for none
 */
public record TrafficConfig(
        long seed,
        int rate,
        Duration duration,
        Map<Scenario, Double> mix,
        double newPhonePercentPerDay,
        int salaryDay,
        int festivalDay) {

    public static final int NATURAL = 0;
    public static final Duration MAX_DURATION = Duration.ofDays(7);

    /** 2% fraud, and enough busy small shops to trip a careless mule rule. */
    public static final Map<Scenario, Double> DEFAULT_MIX = Map.of(
            Scenario.ACCOUNT_TAKEOVER, 0.5,
            Scenario.MONEY_MULE, 0.7,
            Scenario.CARD_TESTING, 0.5,
            Scenario.PAYEE_ADD_SPREE, 0.3,
            Scenario.SMALL_SHOP, 0.5);

    public TrafficConfig {
        Objects.requireNonNull(duration, "duration");
        if (rate < 0 || rate > 1_000_000) {
            throw new IllegalArgumentException("rate must be between 1 and 1,000,000 a second, or natural");
        }
        if (duration.compareTo(Duration.ofSeconds(1)) < 0 || duration.compareTo(MAX_DURATION) > 0) {
            throw new IllegalArgumentException("duration must be between 1 second and 7 days");
        }
        Map<Scenario, Double> copy = new EnumMap<>(Scenario.class);
        double total = 0;
        for (Map.Entry<Scenario, Double> share : mix.entrySet()) {
            if (share.getKey().mixKey().isEmpty()) {
                throw new IllegalArgumentException(share.getKey() + " has no share in the mix");
            }
            if (!(share.getValue() >= 0)) {
                throw new IllegalArgumentException("the share of " + share.getKey() + " must not be negative");
            }
            total += share.getValue();
            copy.put(share.getKey(), share.getValue());
        }
        if (total > 50) {
            throw new IllegalArgumentException("the mix adds up to " + total + "%, but ordinary traffic needs half");
        }
        mix = Map.copyOf(copy);
        if (!(newPhonePercentPerDay >= 0 && newPhonePercentPerDay <= 100)) {
            throw new IllegalArgumentException("newPhonePercentPerDay must be between 0 and 100");
        }
        long days = duration.plusDays(1).minusNanos(1).toDays();
        if (salaryDay < 0 || salaryDay > days || festivalDay < 0 || festivalDay > days) {
            throw new IllegalArgumentException("the run has only " + days + " day(s)");
        }
        if (rate != NATURAL && (salaryDay != 0 || festivalDay != 0)) {
            // A fixed rate leaves no room for a day on which people pay more.
            throw new IllegalArgumentException("salary and festival days need the natural rate");
        }
    }

    /** Default mix, 0.3% new phones a day, no special days. */
    public static TrafficConfig of(long seed, int rate, Duration duration) {
        return new TrafficConfig(seed, rate, duration, DEFAULT_MIX, 0.3, 0, 0);
    }

    public TrafficConfig withMix(Map<Scenario, Double> newMix) {
        return new TrafficConfig(seed, rate, duration, newMix, newPhonePercentPerDay, salaryDay, festivalDay);
    }

    double share(Scenario scenario) {
        return mix.getOrDefault(scenario, 0.0) / 100;
    }

    long durationMicros() {
        return duration.toNanos() / 1_000;
    }
}
