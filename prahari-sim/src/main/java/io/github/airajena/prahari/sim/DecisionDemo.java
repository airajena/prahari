package io.github.airajena.prahari.sim;

import static io.github.airajena.prahari.core.Checkpoint.ADD_PAYEE;
import static io.github.airajena.prahari.core.Checkpoint.PAYMENT;
import static io.github.airajena.prahari.core.rule.RuleAction.BLOCK;
import static io.github.airajena.prahari.core.rule.RuleAction.CHALLENGE;
import static io.github.airajena.prahari.core.rule.RuleAction.REVIEW;
import static io.github.airajena.prahari.core.rule.RuleMode.LIVE;
import static io.github.airajena.prahari.core.rule.RuleMode.SHADOW;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionEngine;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.EngineConfig;
import io.github.airajena.prahari.core.decision.MonotonicClock;
import io.github.airajena.prahari.core.decision.Sequencer;
import io.github.airajena.prahari.core.profile.PayeeProfile;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.profile.UserProfile;
import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import io.github.airajena.prahari.core.rule.RuleSetException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * Sends 100,000 made-up requests to an in-process engine at a fixed 5,000 per second and prints what
 * was decided and how long it took. Then does it again with one shard stalled.
 *
 * <p>Requests leave on a fixed schedule, one virtual thread each, whether or not earlier ones have
 * finished. "From schedule" latency therefore includes any queueing a slow engine causes; "engine"
 * latency covers only the {@code decide} call.
 *
 * <p>Run with {@code ./gradlew :prahari-sim:decisionDemo}. This is a first look, not a benchmark: the
 * sender, the engine and everything else on the laptop share the same cores.
 */
public final class DecisionDemo {

    private static final int REQUESTS = 100_000;
    private static final int WARM_UP = 100_000;
    private static final int PER_SECOND = 5_000;
    private static final int USERS = 20_000;
    private static final int PAYEES = 5_000;

    private DecisionDemo() {}

    public static void main(String[] args) throws Exception {
        run("All shards healthy", false);
        run("Shard 0 stalled", true);
    }

    private static void run(String title, boolean stallShardZero) throws Exception {
        AtomicBoolean stalled = new AtomicBoolean();
        FaultHooks hooks = new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                while (shardId == 0 && stalled.get()) {
                    LockSupport.parkNanos(1_000_000);
                }
            }
        };
        EngineConfig config = EngineConfig.defaults();
        DecisionEngine engine =
                new DecisionEngine(config, sampleRules(), profiles(), new Sequencer(new MonotonicClock(0), 0), hooks);
        engine.start();
        AtomicBoolean running = new AtomicBoolean(true);
        LongAdder recorded = new LongAdder();
        Thread journal = Thread.ofPlatform().daemon().name("demo-journal").start(() -> {
            while (true) {
                boolean last = !running.get();
                if (engine.journal().poll() != null) {
                    recorded.increment();
                } else if (last) {
                    return;
                } else {
                    LockSupport.parkNanos(50_000);
                }
            }
        });

        Random random = new Random(7);
        send(engine, traffic(random, "warm", WARM_UP), PER_SECOND * 4);
        stalled.set(stallShardZero);
        Results results = send(engine, traffic(random, "run", REQUESTS), PER_SECOND);

        System.out.printf(
                "%n== %s: %,d requests at %,d/s, %d shards ==%n", title, REQUESTS, PER_SECOND, config.shardCount());
        Map<String, Integer> mix = new TreeMap<>();
        for (Decision d : results.decisions) {
            mix.merge("action    " + d.action(), 1, Integer::sum);
            if (d.reasons().isEmpty()) {
                mix.merge("reason    (none)", 1, Integer::sum);
            }
            d.reasons().forEach(r -> mix.merge("reason    " + r, 1, Integer::sum));
        }
        mix.forEach((what, count) -> System.out.printf("%-38s %,8d  %6.2f%%%n", what, count, 100.0 * count / REQUESTS));
        print("engine latency", results.engineNanos);
        print("latency from schedule", results.scheduleNanos);

        stalled.set(false);
        engine.close();
        running.set(false);
        journal.join();
        System.out.printf(
                "journal records %,d + unrecorded overloads %,d = %,d requests, warm-up included%n",
                recorded.sum(), engine.unrecordedOverloads(), recorded.sum() + engine.unrecordedOverloads());
    }

    private record Results(Decision[] decisions, long[] engineNanos, long[] scheduleNanos) {}

    private static Results send(DecisionEngine engine, DecisionRequest[] requests, int perSecond) throws Exception {
        int n = requests.length;
        Results results = new Results(new Decision[n], new long[n], new long[n]);
        CountDownLatch done = new CountDownLatch(n);
        long gap = 1_000_000_000L / perSecond;
        long start = System.nanoTime();
        for (int i = 0; i < n; i++) {
            int index = i;
            long scheduled = start + i * gap;
            while (System.nanoTime() < scheduled) {
                Thread.onSpinWait();
            }
            Thread.ofVirtual().start(() -> {
                long from = System.nanoTime();
                results.decisions[index] = engine.decide(requests[index]);
                long to = System.nanoTime();
                results.engineNanos[index] = to - from;
                results.scheduleNanos[index] = to - scheduled;
                done.countDown();
            });
        }
        done.await();
        return results;
    }

    private static void print(String name, long[] nanos) {
        long[] sorted = nanos.clone();
        Arrays.sort(sorted);
        System.out.printf(
                "%-22s p50 %,8.0f µs   p99 %,8.0f µs   p99.9 %,8.0f µs   max %,8.0f µs%n",
                name, at(sorted, 0.50), at(sorted, 0.99), at(sorted, 0.999), at(sorted, 1));
    }

    private static double at(long[] sorted, double quantile) {
        return sorted[(int) Math.min(sorted.length - 1L, (long) (quantile * sorted.length))] / 1_000.0;
    }

    /** One or two rules per fraud scenario, from the rule language spec §13. */
    private static RuleSet sampleRules() throws RuleSetException {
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
    }

    /** Payees below 20 are young personal accounts; the rest are established merchants. */
    private static ProfileSet profiles() {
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
    private static DecisionRequest[] traffic(Random random, String prefix, int n) {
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
