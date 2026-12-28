package io.github.airajena.prahari.sim.traffic;

import static io.github.airajena.prahari.sim.traffic.Draft.USUAL;
import static io.github.airajena.prahari.sim.traffic.Scenario.ACCOUNT_TAKEOVER;
import static io.github.airajena.prahari.sim.traffic.Scenario.CARD_TESTING;
import static io.github.airajena.prahari.sim.traffic.Scenario.MONEY_MULE;
import static io.github.airajena.prahari.sim.traffic.Scenario.PAYEE_ADD_SPREE;
import static io.github.airajena.prahari.sim.traffic.Scenario.SMALL_SHOP;

import io.github.airajena.prahari.core.Checkpoint;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.function.Consumer;

/**
 * Plans everything that happens in several steps: the four kinds of fraud (10 §6) and the busy hours of
 * small shops (10 §7).
 *
 * <p>Each scenario has its own random stream, so changing the share of one leaves the others alone.
 */
final class Incidents {

    /** Device numbers from here on are phones that fraudsters bring along. */
    static final long FRAUD_DEVICES = 1L << 40;

    private static final long SECOND = 1_000_000;
    private static final long MINUTE = 60 * SECOND;
    private static final long HOUR = 60 * MINUTE;
    private static final long DAY = 24 * HOUR;

    private static final List<Category> SHOPPING = List.of(Category.SHOPPING);

    /** One request of an incident, timed from the start of the incident. */
    private record Step(long at, Checkpoint checkpoint, int user, long device, int payee, long rupees) {}

    private final Population population;
    private final TrafficConfig config;
    private final Consumer<Draft> out;

    private SplittableRandom random;
    private List<Step> steps;
    private int turn;
    private long nextDevice = FRAUD_DEVICES;

    Incidents(Population population, TrafficConfig config, Consumer<Draft> out) {
        this.population = population;
        this.config = config;
        this.out = out;
    }

    /**
     * Adds incidents of one scenario until they make up its share of the run, as closely as whole incidents
     * can. An incident may start too late to finish; what comes after the end is not sent and not counted.
     *
     * @param requests expected number of requests in the whole run
     */
    void plan(Scenario scenario, long requests) {
        random = Seeds.stream(config.seed(), scenario.name());
        turn = 0;
        long target = Math.round(requests * config.share(scenario));
        long planned = 0;
        while (true) {
            steps = new ArrayList<>();
            create(scenario);
            steps.sort(Comparator.comparingLong(Step::at));
            long start = startOf(scenario, steps.getLast().at());
            long sent = steps.stream()
                    .filter(s -> start + s.at() < config.durationMicros())
                    .count();
            if (planned + sent - target > target - planned) {
                return;
            }
            planned += sent;
            turn++;
            String actor = scenario.isFraud() ? "%s-%04d".formatted(scenario.mixKey(), turn) : "";
            for (int i = 0; i < sent; i++) {
                Step s = steps.get(i);
                Label label = new Label(scenario, actor, scenario.isFraud() ? i + 1 : 0);
                out.accept(new Draft(
                        start + s.at(), s.checkpoint(), s.user(), s.device(), s.payee(), 100 * s.rupees(), label));
            }
        }
    }

    private long startOf(Scenario scenario, long length) {
        long end = config.durationMicros();
        if (scenario == SMALL_SHOP && config.rate() == TrafficConfig.NATURAL && end >= DAY) {
            long day = random.nextLong(end / DAY);
            return day * DAY + 18 * HOUR + random.nextLong(4 * HOUR);
        }
        // Finish before the end if possible. In a run too short for that, at least spread the starts.
        return random.nextLong(Math.max(end - length, end / 2) + 1);
    }

    private void create(Scenario scenario) {
        switch (scenario) {
            case ACCOUNT_TAKEOVER -> takeOverAccount();
            case MONEY_MULE -> collectAsMule();
            case CARD_TESTING -> testCards();
            case PAYEE_ADD_SPREE -> addManyPayees();
            case SMALL_SHOP -> busyHourOfShop();
            default -> throw new IllegalArgumentException(scenario + " is not planned in steps");
        }
    }

    /** §6.1: a stranger empties an account from their own phone. */
    private void takeOverAccount() {
        int victim = population.person(random);
        long device = nextDevice++;
        List<Integer> added = new ArrayList<>();
        long at = 0;
        if (random.nextInt(100) < 60) {
            for (int left = random.nextInt(1, 3); left > 0; left--) {
                int payee = population.randomMule(random);
                added.add(payee);
                add(at, victim, device, payee);
                at += random.nextLong(10 * SECOND, 40 * SECOND);
            }
            at += random.nextLong(MINUTE, 4 * MINUTE);
        }
        for (int left = random.nextInt(3, 9); left > 0; left--) {
            int payee;
            if (random.nextInt(100) < 20) {
                payee = population.popularMerchant(random, SHOPPING);
            } else if (added.isEmpty()) {
                payee = population.randomMule(random);
            } else {
                payee = added.get(random.nextInt(added.size()));
            }
            pay(at, victim, device, payee, farAboveNormal(victim));
            at += random.nextLong(15 * SECOND, 90 * SECOND);
        }
    }

    /** 3 to 10 times the biggest payment of the last 30 days, or a large one if that is over the limit. */
    private long farAboveNormal(int victim) {
        long rupees = population.userProfile(victim).maxAmount30dPaise() * random.nextInt(30, 101) / 10 / 100;
        return rupees <= Population.MAX_RUPEES
                ? rupees
                : random.nextLong(Population.MAX_RUPEES / 2, Population.MAX_RUPEES + 1);
    }

    /** §6.2: many tricked people pay one new account, which passes the money on. */
    private void collectAsMule() {
        int mule = population.mule(turn);
        long period = random.nextLong(30 * MINUTE, 60 * MINUTE);
        Set<Integer> victims = new HashSet<>();
        int payers = random.nextInt(20, 61);
        long received = 0;
        while (victims.size() < payers) {
            int victim = population.person(random);
            if (!victims.add(victim)) {
                continue;
            }
            long at = random.nextLong(period);
            add(at, victim, USUAL, mule);
            for (int left = random.nextInt(100) < 10 ? 2 : 1; left > 0; left--) {
                at += random.nextLong(10 * SECOND, 3 * MINUTE);
                long rupees = random.nextLong(2_000, 25_001);
                pay(at, victim, USUAL, mule, rupees);
                received += rupees;
            }
        }
        int next = population.mule(turn + 1 + random.nextInt(20));
        long at = period + random.nextLong(6 * MINUTE, 15 * MINUTE);
        add(at, mule, USUAL, next);
        int parts = random.nextInt(1, 4);
        long part = received * random.nextInt(80, 96) / 100 / parts;
        for (int i = 0; i < parts; i++) {
            at += random.nextLong(30 * SECOND, 15 * MINUTE);
            pay(at, mule, USUAL, next, part);
        }
    }

    /** §6.3: many tiny payments to find out which stolen cards work, then perhaps some big ones. */
    private void testCards() {
        int user = random.nextInt(100) < 70 ? population.newAccount(turn) : population.person(random);
        long device = nextDevice++;
        int[] sellers = new int[random.nextInt(1, 6)];
        for (int i = 0; i < sellers.length; i++) {
            sellers[i] = population.popularMerchant(random, SHOPPING);
        }
        long at = 0;
        for (int left = random.nextInt(20, 101); left > 0; left--) {
            pay(at, user, device, sellers[random.nextInt(sellers.length)], random.nextLong(1, 11));
            at += random.nextLong(3 * SECOND, 15 * SECOND);
        }
        if (random.nextInt(100) < 50) {
            for (int left = random.nextInt(1, 3); left > 0; left--) {
                at += random.nextLong(MINUTE, 15 * MINUTE);
                pay(at, user, device, sellers[random.nextInt(sellers.length)], random.nextLong(5_000, 50_001));
            }
        }
    }

    /** §6.4: many payees added in a short time, then large payments to some of them. */
    private void addManyPayees() {
        int victim = population.person(random);
        long device = random.nextInt(100) < 60 ? nextDevice++ : USUAL;
        int count = random.nextInt(5, 16);
        List<Integer> added = new ArrayList<>();
        long at = 0;
        while (added.size() < count) {
            int payee = population.randomMule(random);
            if (!added.contains(payee)) {
                added.add(payee);
                add(at, victim, device, payee);
                at += random.nextLong(30 * SECOND, 180 * SECOND);
            }
        }
        for (int left = random.nextInt(1, 6); left > 0; left--) {
            pay(
                    at + random.nextLong(HOUR),
                    victim,
                    device,
                    added.get(random.nextInt(count)),
                    random.nextLong(10_000, Population.MAX_RUPEES + 1));
        }
    }

    /** §7: honest, but from the outside it looks like a mule collecting money. */
    private void busyHourOfShop() {
        int shop = population.shop(random);
        for (int left = random.nextInt(20, 81); left > 0; left--) {
            pay(random.nextLong(HOUR), population.otherPerson(random, shop), USUAL, shop, random.nextLong(20, 501));
        }
    }

    private void add(long at, int user, long device, int payee) {
        steps.add(new Step(at, Checkpoint.ADD_PAYEE, user, device, payee, 0));
    }

    private void pay(long at, int user, long device, int payee, long rupees) {
        steps.add(new Step(at, Checkpoint.PAYMENT, user, device, payee, rupees));
    }
}
