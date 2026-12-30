package io.github.airajena.prahari.sim.traffic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What becomes of simulated payments (10 §9.5). */
class AftermathTest {

    private static final Duration DELAY = Duration.ofHours(3);
    private static final int PAYMENTS = 20_000;

    private static List<Aftermath> of(int payment, Checkpoint checkpoint, Scenario scenario, DecisionAction action) {
        DecisionRequest request =
                new DecisionRequest("r" + payment, checkpoint, "U1", "D1", "P1", 100, "", false, false);
        return Aftermath.of(42, request, scenario, action, DELAY);
    }

    private static List<List<Aftermath>> many(Scenario scenario) {
        List<List<Aftermath>> all = new ArrayList<>();
        for (int i = 0; i < PAYMENTS; i++) {
            all.add(of(i, Checkpoint.PAYMENT, scenario, DecisionAction.ALLOW));
        }
        return all;
    }

    private static double share(List<List<Aftermath>> all, EventType type) {
        return (double) all.stream()
                        .filter(one -> one.stream().anyMatch(a -> a.type() == type))
                        .count()
                / all.size();
    }

    @Test
    void whatWasStoppedHasNoOutcome() {
        assertThat(of(1, Checkpoint.PAYMENT, Scenario.HONEST, DecisionAction.BLOCK))
                .isEmpty();
        assertThat(of(1, Checkpoint.PAYMENT, Scenario.MONEY_MULE, DecisionAction.CHALLENGE))
                .as("a fraudster fails the challenge")
                .isEmpty();
        assertThat(of(1, Checkpoint.PAYMENT, Scenario.HONEST, DecisionAction.CHALLENGE))
                .as("the customer passes it")
                .hasSize(1);
        assertThat(of(1, Checkpoint.ADD_PAYEE, Scenario.HONEST, DecisionAction.ALLOW))
                .as("no money moves")
                .isEmpty();
    }

    @Test
    void honestPaymentsWorkOrSometimesFail() {
        List<List<Aftermath>> all = many(Scenario.HONEST);
        assertThat(all).allMatch(one -> one.size() == 1);
        assertThat(share(all, EventType.FAILED)).isCloseTo(0.03, within(0.005));
        assertThat(share(all, EventType.SUCCESS)).isCloseTo(0.97, within(0.005));
    }

    @Test
    void manyFraudsAreReportedLater() {
        List<List<Aftermath>> all = many(Scenario.CARD_TESTING);
        assertThat(share(all, EventType.FAILED)).isCloseTo(0.5, within(0.02));
        assertThat(share(all, EventType.CHARGEBACK)).isCloseTo(0.5 * 0.6 / 2, within(0.02));
        assertThat(share(all, EventType.FRAUD_CONFIRMED)).isCloseTo(0.5 * 0.6 / 2, within(0.02));
        assertThat(all)
                .as("who failed lost nothing")
                .noneMatch(one -> one.size() == 2 && one.getFirst().type() == EventType.FAILED);
    }

    @Test
    void nothingIsHeardBeforeItHappens() {
        Duration latest = Duration.ZERO;
        for (List<Aftermath> one : many(Scenario.MONEY_MULE)) {
            assertThat(one.getFirst().heardAfter()).isLessThan(Aftermath.SETTLED);
            for (Aftermath a : one) {
                assertThat(a.happensAfter()).isPositive().isLessThanOrEqualTo(a.heardAfter());
                Duration late = a.heardAfter().minus(a.happensAfter());
                latest = late.compareTo(latest) > 0 ? late : latest;
            }
            assertThat(one.getLast().happensAfter())
                    .isGreaterThanOrEqualTo(one.getFirst().happensAfter());
        }
        assertThat(latest).isBetween(DELAY.multipliedBy(9).dividedBy(10), DELAY);
    }

    @Test
    void theSeedDecidesEverything() {
        assertThat(many(Scenario.MONEY_MULE)).isEqualTo(many(Scenario.MONEY_MULE));
    }
}
