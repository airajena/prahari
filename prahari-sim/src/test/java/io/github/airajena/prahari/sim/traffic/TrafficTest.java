package io.github.airajena.prahari.sim.traffic;

import static io.github.airajena.prahari.core.Checkpoint.ADD_PAYEE;
import static io.github.airajena.prahari.core.Checkpoint.PAYMENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.profile.ProfileSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;
import org.junit.jupiter.params.provider.ValueSource;

class TrafficTest {

    private static final long HOUR = 3_600_000_000L;
    private static final Duration DAY = Duration.ofDays(1);

    private static final Population POPULATION = new Population(42, 20_000);
    private static final ProfileSet PROFILES = POPULATION.profileSet(1);

    /** One natural day: about 85,000 requests. */
    private static final List<PlannedRequest> NATURAL_DAY = all(TrafficConfig.of(42, TrafficConfig.NATURAL, DAY));

    private static List<PlannedRequest> all(TrafficConfig config) {
        List<PlannedRequest> all = new ArrayList<>();
        new Traffic(POPULATION, config).forEachRemaining(all::add);
        return all;
    }

    @ParameterizedTest
    @ValueSource(ints = {TrafficConfig.NATURAL, 2})
    void sameSeedGivesTheSameRequestsAndLabels(int rate) {
        TrafficConfig config = TrafficConfig.of(5, rate, Duration.ofHours(6));
        List<PlannedRequest> first = all(config);

        List<PlannedRequest> again = new ArrayList<>();
        new Traffic(new Population(42, 20_000), config).forEachRemaining(again::add);

        assertThat(again).isEqualTo(first);
        assertThat(all(TrafficConfig.of(6, rate, Duration.ofHours(6)))).isNotEqualTo(first);
    }

    @Test
    void fixedRateIsExact() {
        List<PlannedRequest> all = all(TrafficConfig.of(1, 300, Duration.ofMinutes(10)));
        assertThat(all).hasSize(180_000);
        for (int i = 0; i < all.size(); i++) {
            assertThat(all.get(i).offsetMicros()).isEqualTo(i * 1_000_000L / 300);
        }
    }

    @Test
    void eachScenarioGetsItsShareAtAFixedRate() {
        checkShares(new Traffic(POPULATION, TrafficConfig.of(3, 200, Duration.ofHours(1))));
    }

    @Test
    void eachScenarioGetsItsShareAtTheNaturalRate() {
        checkShares(NATURAL_DAY.iterator());
    }

    private static void checkShares(Iterator<PlannedRequest> all) {
        Map<Scenario, Integer> counts = new HashMap<>();
        all.forEachRemaining(p -> counts.merge(p.label().scenario(), 1, Integer::sum));
        int total = counts.values().stream().mapToInt(Integer::intValue).sum();
        TrafficConfig.DEFAULT_MIX.forEach(
                (scenario, percent) -> assertThat(100.0 * counts.getOrDefault(scenario, 0) / total)
                        .as("%% of requests from %s", scenario)
                        .isCloseTo(percent, within(percent / 10)));
    }

    @Test
    void naturalDayFollowsTheClockAndTheUsersHabits() {
        long[] perQuarter = new long[4];
        long before = 0;
        long everyday = 0;
        for (PlannedRequest p : NATURAL_DAY) {
            assertThat(p.offsetMicros()).isBetween(before, 24 * HOUR - 1);
            before = p.offsetMicros();
            if (p.label().scenario() == Scenario.HONEST && p.request().checkpoint() == PAYMENT) {
                everyday++;
                perQuarter[(int) (p.offsetMicros() / (6 * HOUR))]++;
            }
        }
        assertThat((double) everyday / POPULATION.people()).isCloseTo(3.98, within(0.1));
        double[] expected = {5, 25, 30, 40};
        for (int i = 0; i < 4; i++) {
            assertThat(100.0 * perQuarter[i] / everyday).isCloseTo(expected[i], within(1.0));
        }
    }

    @Test
    void fraudDoesNotChangeWhatHonestUsersDo() {
        TrafficConfig config = TrafficConfig.of(42, TrafficConfig.NATURAL, DAY);
        List<List<Object>> without = honest(all(config.withMix(Map.of())));
        assertThat(honest(NATURAL_DAY)).isEqualTo(without);
    }

    /** Without the request ID, which depends on the position in the whole run. */
    private static List<List<Object>> honest(List<PlannedRequest> all) {
        return all.stream()
                .filter(p ->
                        p.label().scenario() == Scenario.HONEST || p.label().scenario() == Scenario.NEW_PHONE)
                .map(p -> List.<Object>of(
                        p.offsetMicros(),
                        p.request().checkpoint(),
                        p.request().userId(),
                        p.request().deviceId(),
                        p.request().payeeId(),
                        p.request().amountPaise()))
                .toList();
    }

    @Test
    void everyoneInTheTrafficHasAProfile() {
        for (PlannedRequest p : NATURAL_DAY) {
            assertThat(PROFILES.users()).containsKey(p.request().userId());
            assertThat(PROFILES.payees()).containsKey(p.request().payeeId());
        }
    }

    @Test
    void liveAmountsAgreeWithProfiles() {
        Map<String, List<Long>> amounts = new HashMap<>();
        for (PlannedRequest p : NATURAL_DAY) {
            if (p.label().scenario() == Scenario.HONEST && p.request().checkpoint() == PAYMENT) {
                amounts.computeIfAbsent(p.request().userId(), u -> new ArrayList<>())
                        .add(p.request().amountPaise());
            }
        }
        double live = 0;
        double history = 0;
        int checked = 0;
        int close = 0;
        for (Map.Entry<String, List<Long>> user : amounts.entrySet()) {
            double average = user.getValue().stream()
                    .mapToLong(Long::longValue)
                    .average()
                    .orElseThrow();
            double usual = PROFILES.users().get(user.getKey()).avgAmount30dPaise();
            live += average * user.getValue().size();
            history += usual * user.getValue().size();
            if (user.getValue().size() >= 10) {
                checked++;
                close += average > usual / 3 && average < usual * 3 ? 1 : 0;
            }
        }
        assertThat(live / history).isCloseTo(1, within(0.03));
        assertThat(checked).isGreaterThan(500);
        assertThat((double) close / checked).isGreaterThan(0.95);
    }

    @Test
    void idsGiveNothingAway() {
        Set<String> requestIds = new HashSet<>();
        for (PlannedRequest p : NATURAL_DAY) {
            DecisionRequest r = p.request();
            assertThat(r.requestId()).matches("[0-9a-f]{32}");
            assertThat(r.userId()).matches("a[0-9a-f]{16}");
            assertThat(r.payeeId()).matches("a[0-9a-f]{16}");
            assertThat(r.deviceId()).matches("d[0-9a-f]{16}");
            assertThat(r.metadata()).isEmpty();
            assertThat(requestIds.add(r.requestId())).isTrue();
        }
        // The first hex digit is spread evenly over fraud and honest devices alike.
        int[] fraud = new int[16];
        NATURAL_DAY.stream()
                .filter(p -> p.label().scenario().isFraud())
                .map(p -> p.request().deviceId())
                .distinct()
                .forEach(id -> fraud[Character.digit(id.charAt(1), 16)]++);
        assertThat(Arrays.stream(fraud).filter(n -> n > 0).count()).isEqualTo(16);
    }

    @ParameterizedTest
    @EnumSource(
            value = Scenario.class,
            mode = Mode.INCLUDE,
            names = {"ACCOUNT_TAKEOVER", "MONEY_MULE", "CARD_TESTING", "PAYEE_ADD_SPREE"})
    void incidentsFollowTheirScript(Scenario scenario) {
        Map<String, List<PlannedRequest>> incidents = new HashMap<>();
        for (PlannedRequest p : NATURAL_DAY) {
            if (p.label().scenario() == scenario) {
                incidents
                        .computeIfAbsent(p.label().actorId(), a -> new ArrayList<>())
                        .add(p);
            }
        }
        assertThat(incidents).isNotEmpty();
        incidents.forEach((actor, steps) -> {
            assertThat(actor).startsWith(scenario.mixKey() + "-");
            for (int i = 0; i < steps.size(); i++) {
                assertThat(steps.get(i).label().step()).isEqualTo(i + 1);
            }
            List<DecisionRequest> adds = requests(steps, true);
            List<DecisionRequest> payments = requests(steps, false);
            switch (scenario) {
                case ACCOUNT_TAKEOVER -> {
                    assertThat(payments).hasSizeBetween(3, 8);
                    assertThat(adds).hasSizeLessThanOrEqualTo(2);
                    assertThat(steps).extracting(p -> p.request().deviceIsNew()).containsOnly(true);
                    assertThat(steps)
                            .extracting(p -> p.request().userId())
                            .containsOnly(payments.getFirst().userId());
                    long max =
                            PROFILES.users().get(payments.getFirst().userId()).maxAmount30dPaise();
                    long least = Math.min(3 * max, 5_000_000) - 100; // whole rupees
                    assertThat(payments)
                            .allSatisfy(r -> assertThat(r.amountPaise()).isBetween(least, 10_000_000L));
                }
                case MONEY_MULE -> {
                    String mule = adds.getFirst().payeeId();
                    List<DecisionRequest> in = payments.stream()
                            .filter(r -> r.payeeId().equals(mule))
                            .toList();
                    List<DecisionRequest> out = payments.stream()
                            .filter(r -> r.userId().equals(mule))
                            .toList();
                    assertThat(in.stream().map(DecisionRequest::userId).distinct())
                            .hasSizeBetween(20, 60);
                    // Their usual phones. One or two may really have switched today.
                    assertThat(in.stream().filter(DecisionRequest::deviceIsNew)).hasSizeLessThanOrEqualTo(2);
                    assertThat(out).hasSizeBetween(1, 3);
                    assertThat(in.size() + out.size()).isEqualTo(payments.size());
                    double passedOn = (double) out.stream()
                                    .mapToLong(DecisionRequest::amountPaise)
                                    .sum()
                            / in.stream()
                                    .mapToLong(DecisionRequest::amountPaise)
                                    .sum();
                    assertThat(passedOn).isBetween(0.79, 0.95);
                    assertThat(PROFILES.payees().get(mule).accountAgeDays()).isBetween(1L, 14L);
                }
                case CARD_TESTING -> {
                    assertThat(adds).isEmpty();
                    assertThat(payments.stream().filter(r -> r.amountPaise() <= 1_000))
                            .hasSizeBetween(20, 100);
                    assertThat(payments.stream().filter(r -> r.amountPaise() >= 500_000))
                            .hasSizeBetween(0, 2);
                    assertThat(payments.stream().map(DecisionRequest::deviceId).distinct())
                            .hasSize(1);
                    assertThat(payments)
                            .allSatisfy(r -> assertThat(r.merchantCategory()).isEqualTo("SHOPPING"));
                }
                default -> {
                    assertThat(adds).hasSizeBetween(5, 15);
                    assertThat(payments).hasSizeBetween(1, 5);
                    assertThat(adds)
                            .extracting(DecisionRequest::payeeId)
                            .containsAll(payments.stream()
                                    .map(DecisionRequest::payeeId)
                                    .toList());
                    assertThat(payments)
                            .allSatisfy(r -> assertThat(r.amountPaise()).isBetween(1_000_000L, 10_000_000L));
                }
            }
        });
    }

    private static List<DecisionRequest> requests(List<PlannedRequest> steps, boolean adds) {
        return steps.stream()
                .map(PlannedRequest::request)
                .filter(r -> (r.checkpoint() == ADD_PAYEE) == adds)
                .toList();
    }

    @Test
    void aNewPersonIsAddedBeforeTheFirstPaymentAndIsNewUntilThen() {
        Set<List<String>> added = new HashSet<>();
        Set<List<String>> paid = new HashSet<>();
        int firstPayments = 0;
        for (PlannedRequest p : NATURAL_DAY) {
            DecisionRequest r = p.request();
            List<String> pair = List.of(r.userId(), r.payeeId());
            if (r.checkpoint() == ADD_PAYEE) {
                assertThat(r.amountPaise()).isZero();
                assertThat(r.merchantCategory()).isEmpty();
                added.add(pair);
                continue;
            }
            if (p.label().scenario() == Scenario.HONEST
                    && r.payeeIsNew()
                    && r.merchantCategory().equals("P2P")) {
                assertThat(added).contains(pair);
                firstPayments++;
            }
            if (!paid.add(pair)) {
                assertThat(r.payeeIsNew()).isFalse();
            }
        }
        assertThat(firstPayments).isGreaterThan(1_000);
    }

    @Test
    void aNewPhoneCountsAsNewForOneDay() {
        TrafficConfig twoDays = new TrafficConfig(9, TrafficConfig.NATURAL, Duration.ofDays(2), Map.of(), 5, 0, 0);
        Map<String, Long> firstUse = new HashMap<>();
        Set<String> switched = new HashSet<>();
        int later = 0;
        for (PlannedRequest p : all(twoDays)) {
            DecisionRequest r = p.request();
            boolean expected = p.label().scenario() == Scenario.NEW_PHONE;
            if (r.checkpoint() == ADD_PAYEE || expected) {
                if (r.deviceIsNew()) {
                    firstUse.putIfAbsent(r.deviceId(), p.offsetMicros());
                    switched.add(r.userId());
                }
            }
            if (firstUse.containsKey(r.deviceId())) {
                boolean young = p.offsetMicros() - firstUse.get(r.deviceId()) < 24 * HOUR;
                assertThat(r.deviceIsNew()).isEqualTo(young);
                later += young ? 0 : 1;
            } else {
                assertThat(r.deviceIsNew()).isFalse();
            }
        }
        assertThat(later).isPositive();
        // 5% of users a day, for two days
        assertThat(switched.size() / (double) POPULATION.people()).isCloseTo(0.0975, within(0.01));
    }

    @Test
    void smallShopsHaveBusyEvenings() {
        List<PlannedRequest> shops = NATURAL_DAY.stream()
                .filter(p -> p.label().scenario() == Scenario.SMALL_SHOP)
                .toList();
        assertThat(shops).allSatisfy(p -> {
            assertThat(p.offsetMicros()).isBetween(18 * HOUR, 23 * HOUR);
            assertThat(p.request().amountPaise()).isBetween(2_000L, 50_000L);
            assertThat(PROFILES.payees().get(p.request().payeeId()).accountAgeDays())
                    .isGreaterThan(365);
            assertThat(p.label().actorId()).isEmpty();
        });
    }

    @Test
    void salaryDayAndFestivalAddTheirPaymentsOnThatDayOnly() {
        TrafficConfig config = new TrafficConfig(4, TrafficConfig.NATURAL, Duration.ofDays(2), Map.of(), 0, 1, 2);
        Map<Scenario, List<PlannedRequest>> byScenario = new HashMap<>();
        for (PlannedRequest p : all(config)) {
            byScenario
                    .computeIfAbsent(p.label().scenario(), s -> new ArrayList<>())
                    .add(p);
        }
        List<PlannedRequest> rent = byScenario.get(Scenario.SALARY_DAY);
        assertThat(rent.size() / (double) POPULATION.people()).isCloseTo(0.6, within(0.02));
        assertThat(rent).allSatisfy(p -> {
            assertThat(p.offsetMicros()).isLessThan(24 * HOUR);
            assertThat(p.request().amountPaise()).isBetween(800_000L, 4_000_000L);
            assertThat(p.request().payeeIsNew()).isFalse();
        });
        assertThat(byScenario.get(Scenario.FESTIVAL)).isNotEmpty().allSatisfy(p -> {
            assertThat(p.offsetMicros()).isGreaterThanOrEqualTo(24 * HOUR);
            assertThat(p.request().merchantCategory()).isIn("SHOPPING", "GROCERY");
        });
        long firstDay = byScenario.get(Scenario.HONEST).stream()
                .filter(p -> p.offsetMicros() < 24 * HOUR)
                .count();
        double moreOften = firstDay / (double) (byScenario.get(Scenario.HONEST).size() - firstDay);
        assertThat(moreOften).isCloseTo(1.5, within(0.03));
    }

    @Test
    void refusesSettingsThatMakeNoSense() {
        assertThatThrownBy(() -> TrafficConfig.of(1, -1, DAY)).hasMessageContaining("rate");
        assertThatThrownBy(() -> TrafficConfig.of(1, 10, Duration.ofDays(8))).hasMessageContaining("duration");
        assertThatThrownBy(() -> TrafficConfig.of(1, 10, DAY).withMix(Map.of(Scenario.HONEST, 1.0)))
                .hasMessageContaining("no share");
        assertThatThrownBy(() -> TrafficConfig.of(1, 10, DAY).withMix(Map.of(Scenario.MONEY_MULE, 51.0)))
                .hasMessageContaining("half");
        assertThatThrownBy(() -> new TrafficConfig(1, 10, DAY, Map.of(), 0, 1, 0))
                .hasMessageContaining("natural");
        assertThatThrownBy(() -> new TrafficConfig(1, 0, DAY, Map.of(), 0, 2, 0))
                .hasMessageContaining("day");
        assertThatThrownBy(() -> new Population(1, 10)).hasMessageContaining("users");
    }
}
