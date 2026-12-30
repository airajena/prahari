package io.github.airajena.prahari.sim.traffic;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

/**
 * What becomes of a payment after Prahari's answer (10 §9.5): it works or fails within seconds, and some frauds are
 * reported much later. Everything depends only on the seed, the request and the answer.
 *
 * @param happensAfter time from the answer until it happens
 * @param heardAfter time from the answer until the outcome feed tells it, never before it happens
 */
public record Aftermath(EventType type, Duration happensAfter, Duration heardAfter) {

    /** No payment is finished or failed later than this. */
    public static final Duration SETTLED = Duration.ofSeconds(5);

    private static final double FAILS = 0.03;
    /** Whoever tries stolen cards often picks one that is blocked already. */
    private static final double CARD_TEST_FAILS = 0.5;

    private static final double REPORTED = 0.6;

    /** @param reportDelay how long it takes at most until a fraud is noticed, and then until the feed tells it */
    public static List<Aftermath> of(
            long seed, DecisionRequest request, Scenario scenario, DecisionAction action, Duration reportDelay) {
        boolean stopped = action == DecisionAction.BLOCK || action == DecisionAction.CHALLENGE && scenario.isFraud();
        if (request.checkpoint() != Checkpoint.PAYMENT || stopped) {
            return List.of();
        }
        SplittableRandom random =
                new SplittableRandom(seed * 31 + request.requestId().hashCode());
        List<Aftermath> all = new ArrayList<>();
        boolean fails = random.nextDouble() < (scenario == Scenario.CARD_TESTING ? CARD_TEST_FAILS : FAILS);
        Duration settled = Duration.ofMillis(random.nextLong(500, 3_000));
        all.add(new Aftermath(
                fails ? EventType.FAILED : EventType.SUCCESS,
                settled,
                settled.plusMillis(random.nextLong(SETTLED.toMillis() - 3_000))));
        if (!fails && scenario.isFraud() && random.nextDouble() < REPORTED) {
            Duration noticed = settled.plusMillis(random.nextLong(reportDelay.toMillis() + 1));
            all.add(new Aftermath(
                    random.nextBoolean() ? EventType.CHARGEBACK : EventType.FRAUD_CONFIRMED,
                    noticed,
                    noticed.plusMillis(random.nextLong(reportDelay.toMillis() + 1))));
        }
        return all;
    }
}
