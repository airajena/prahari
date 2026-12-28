package io.github.airajena.prahari.sim.traffic;

import static io.github.airajena.prahari.core.Checkpoint.ADD_PAYEE;
import static io.github.airajena.prahari.sim.traffic.Draft.USUAL;

import io.github.airajena.prahari.core.decision.DecisionRequest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.SplittableRandom;

/**
 * All requests of one run in time order, made one by one while the run goes on (10 §5 to §9).
 *
 * <p>At a fixed rate, request number i is due at i ÷ rate seconds. Fraud and follow-up payments take the
 * first free slot after their time, and ordinary payments fill the rest, so the rate is exact. At the
 * natural rate, every user pays as often and at such times of day as their habits say. The run then
 * starts at midnight.
 *
 * <p>Nothing here looks at the real time, so the same config always gives the same requests. Used by one
 * thread.
 */
public final class Traffic implements Iterator<PlannedRequest> {

    private static final long SECOND = 1_000_000;
    private static final long HOUR = 3_600 * SECOND;
    private static final long DAY = 24 * HOUR;

    /** Device numbers from here on are new phones of honest users. */
    private static final long NEW_PHONES = 1L << 41;

    /** Extra requests per ordinary payment: about 5% go to a new person, who is added first. */
    private static final double ADDS_PER_PAYMENT = 0.05;

    private static final Label ORDINARY = new Label(Scenario.HONEST, "", 0);
    private static final Label NEW_PHONE = new Label(Scenario.NEW_PHONE, "", 0);
    private static final Label SALARY_DAY = new Label(Scenario.SALARY_DAY, "", 0);
    private static final Label FESTIVAL = new Label(Scenario.FESTIVAL, "", 0);

    private static final List<Category> FESTIVE = List.of(Category.SHOPPING, Category.GROCERY);

    // Why a user pays, in the low bits of an arrival.
    private static final int EVERYDAY = 0;
    private static final int RENT = 1;
    private static final int FESTIVE_SHOPPING = 2;

    private static final int USER_BITS = 21;
    private static final int KIND_BITS = 2;

    private record Waiting(Draft draft, long order) {}

    private final Population population;
    private final TrafficConfig config;
    private final SplittableRandom random;
    private final SplittableRandom ids;

    private final PriorityQueue<Waiting> waiting = new PriorityQueue<>((a, b) -> {
        int byTime = Long.compare(a.draft().atMicros(), b.draft().atMicros());
        return byTime != 0 ? byTime : Long.compare(a.order(), b.order());
    });
    private long nextOrder;

    /** Natural rate only: when each user pays, as {@code time | user | kind}, sorted. */
    private final long[] arrivals;

    private int nextArrival;
    private final long slots;
    private long nextSlot;

    private final Map<Integer, Long> newPhones = new HashMap<>();
    private long nextPhone = NEW_PHONES;
    private final Map<Long, Long> firstUse = new HashMap<>();
    private final Set<Long> paid = new HashSet<>();
    private PlannedRequest next;

    public Traffic(Population population, TrafficConfig config) {
        this.population = population;
        this.config = config;
        this.random = Seeds.stream(config.seed(), "honest");
        this.ids = Seeds.stream(config.seed(), "request-ids");
        long expected;
        if (config.rate() == TrafficConfig.NATURAL) {
            arrivals = naturalArrivals(Seeds.stream(config.seed(), "arrivals"));
            slots = 0;
            double ordinary = 1;
            for (Scenario scenario : Scenario.values()) {
                ordinary -= config.share(scenario);
            }
            expected = Math.round(arrivals.length * (1 + ADDS_PER_PAYMENT) / ordinary);
        } else {
            arrivals = new long[0];
            slots = config.rate() * config.durationMicros() / SECOND;
            expected = slots;
        }
        Incidents incidents = new Incidents(population, config, this::schedule);
        for (Scenario scenario : Scenario.values()) {
            if (config.share(scenario) > 0) {
                incidents.plan(scenario, expected);
            }
        }
        next = create();
    }

    @Override
    public boolean hasNext() {
        return next != null;
    }

    @Override
    public PlannedRequest next() {
        if (next == null) {
            throw new NoSuchElementException();
        }
        PlannedRequest result = next;
        next = create();
        return result;
    }

    private void schedule(Draft draft) {
        waiting.add(new Waiting(draft, nextOrder++));
    }

    private PlannedRequest create() {
        long due = waiting.isEmpty() ? Long.MAX_VALUE : waiting.peek().draft().atMicros();
        if (config.rate() != TrafficConfig.NATURAL) {
            if (nextSlot == slots) {
                return null;
            }
            long at = nextSlot++ * SECOND / config.rate();
            return due <= at
                    ? finish(at, waiting.remove().draft())
                    : finish(at, honest(at, population.activePerson(random), EVERYDAY));
        }
        long arrival = nextArrival == arrivals.length ? Long.MAX_VALUE : arrivals[nextArrival];
        long at = arrival >>> (USER_BITS + KIND_BITS);
        if (Math.min(at, due) >= config.durationMicros()) {
            return null;
        }
        if (due <= at) {
            return finish(due, waiting.remove().draft());
        }
        nextArrival++;
        int user = (int) (arrival >>> KIND_BITS) & ((1 << USER_BITS) - 1);
        return finish(at, honest(at, user, (int) arrival & ((1 << KIND_BITS) - 1)));
    }

    // Honest users

    private long[] naturalArrivals(SplittableRandom random) {
        long[] found = new long[1 << 16];
        int size = 0;
        for (int day = 1; (day - 1) * DAY < config.durationMicros(); day++) {
            for (int user = 0; user < population.people(); user++) {
                int everyday = population.paymentsToday(random, user);
                int rent = 0;
                int festive = 0;
                if (day == config.salaryDay()) {
                    rent = random.nextInt(100) < 60 ? 1 : 0;
                    everyday += (everyday + random.nextInt(2)) / 2;
                }
                if (day == config.festivalDay() && random.nextInt(100) < 30) {
                    // About half of a user's payments are shopping and groceries: 2 to 4 times as many.
                    festive = random.nextInt(1, 4) * (everyday + 1) / 2;
                }
                for (int i = 0; i < everyday + rent + festive; i++) {
                    int kind = i < everyday ? EVERYDAY : i < everyday + rent ? RENT : FESTIVE_SHOPPING;
                    long at = (day - 1) * DAY + timeOfDay(random);
                    if (at < config.durationMicros()) {
                        if (size == found.length) {
                            found = Arrays.copyOf(found, 2 * size);
                        }
                        found[size++] = (at << USER_BITS | user) << KIND_BITS | kind;
                    }
                }
            }
        }
        long[] sorted = Arrays.copyOf(found, size);
        Arrays.sort(sorted);
        return sorted;
    }

    /** 5% of payments at night, 25% in the morning, 30% in the afternoon, 40% in the evening. */
    private static long timeOfDay(SplittableRandom random) {
        int percent = random.nextInt(100);
        int quarter = percent < 5 ? 0 : percent < 30 ? 1 : percent < 60 ? 2 : 3;
        return quarter * 6 * HOUR + random.nextLong(6 * HOUR);
    }

    /**
     * What an honest user does now. Before paying a person for the first time they add them as a payee, and
     * the payment follows a little later.
     */
    private Draft honest(long at, int user, int kind) {
        Label label;
        int payee;
        long rupees;
        switch (kind) {
            case RENT -> {
                payee = population.friend(random, user);
                rupees = random.nextLong(8_000, 40_001);
                label = SALARY_DAY;
            }
            case FESTIVE_SHOPPING -> {
                payee = population.popularMerchant(random, FESTIVE);
                rupees = Math.min(
                        population.usualRupees(random, user, population.category(payee)) * random.nextInt(15, 31) / 10,
                        Population.MAX_RUPEES);
                label = FESTIVAL;
            }
            default -> {
                payee = population.usualPayee(random, user);
                rupees = population.usualRupees(random, user, population.category(payee));
                label = ORDINARY;
            }
        }
        if (random.nextDouble() * 100 * population.averagePerDay(user) < config.newPhonePercentPerDay()) {
            newPhones.put(user, nextPhone++);
        }
        long device = usualDevice(user);
        int devices = population.deviceCount(user);
        if (random.nextInt(100) < 10 && devices > 1) {
            device = deviceOf(user, random.nextInt(1, devices));
        }
        if (label == ORDINARY && isNew(device, at)) {
            label = NEW_PHONE;
        }
        long payAt = at + random.nextLong(5 * SECOND, 180 * SECOND); // always drawn, to keep the stream in step
        if (population.isMerchant(payee) || knows(user, payee)) {
            return Draft.payment(at, user, device, payee, rupees, label);
        }
        schedule(Draft.payment(payAt, user, device, payee, rupees, label));
        return Draft.addPayee(at, user, device, payee, label);
    }

    private static long deviceOf(int account, int number) {
        return (long) account * Population.DEVICES_PER_ACCOUNT + number;
    }

    private long usualDevice(int account) {
        return newPhones.getOrDefault(account, deviceOf(account, 0));
    }

    // What the payment service knows

    /** A device counts as new for a day after its first use, not only for the very first request. */
    private boolean isNew(long device, long at) {
        return device >= Incidents.FRAUD_DEVICES && at - firstUse.getOrDefault(device, at) < DAY;
    }

    private boolean knows(int user, int payee) {
        return population.isFavourite(user, payee) || paid.contains(pair(user, payee));
    }

    private static long pair(int user, int payee) {
        return (long) user << 32 | payee;
    }

    private PlannedRequest finish(long at, Draft draft) {
        int user = draft.user();
        long device = draft.device() == USUAL ? usualDevice(user) : draft.device();
        boolean adding = draft.checkpoint() == ADD_PAYEE;
        boolean payeeIsNew = !knows(user, draft.payee());
        boolean deviceIsNew = isNew(device, at);
        if (device >= Incidents.FRAUD_DEVICES) {
            firstUse.putIfAbsent(device, at);
        }
        if (!adding && payeeIsNew) {
            paid.add(pair(user, draft.payee()));
        }
        DecisionRequest request = new DecisionRequest(
                Seeds.requestId(ids),
                draft.checkpoint(),
                population.accountId(user),
                population.deviceId(device),
                population.accountId(draft.payee()),
                draft.paise(),
                adding ? "" : population.category(draft.payee()).name(),
                deviceIsNew,
                payeeIsNew);
        return new PlannedRequest(at, request, draft.label());
    }
}
