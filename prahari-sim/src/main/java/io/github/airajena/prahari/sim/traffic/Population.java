package io.github.airajena.prahari.sim.traffic;

import io.github.airajena.prahari.core.profile.PayeeProfile;
import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.core.profile.UserProfile;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.function.BiConsumer;
import java.util.stream.IntStream;

/**
 * Everyone who pays or gets paid, their habits, and their last 30 days as profiles (10 §4, §5 and §8).
 *
 * <p>Accounts are numbered: people first, then merchants, mule accounts, and accounts opened a few days
 * ago for card testing. The numbers stay inside the simulator. IDs look the same for all of them.
 *
 * <p>Profiles are drawn with the same methods that pick live payees and amounts, so history and traffic
 * agree. Immutable once built.
 */
public final class Population {

    public static final int MIN_USERS = 1_000;
    public static final int MAX_USERS = 2_000_000;

    /** Largest everyday payment. */
    static final int MAX_RUPEES = 100_000;

    static final int DEVICES_PER_ACCOUNT = 4;

    private static final int MIN_DAYS_OLD = 30;
    private static final int MAX_DAYS_OLD = 8 * 365;

    private final long seed;
    private final int people;
    private final int merchants;
    private final int fraudAccounts;
    private final String[] accountIds;

    private final byte[] activity;
    private final byte[] spending;
    private final byte[] deviceCounts;
    private final int[][] favouriteMerchants;
    private final int[][] friends;
    private final Category[] merchantCategories;
    private final int[] shops;

    private final UserProfile[] userProfiles;
    private final PayeeProfile[] payeeProfiles;

    public Population(long seed, int users) {
        if (users < MIN_USERS || users > MAX_USERS) {
            throw new IllegalArgumentException("users must be between " + MIN_USERS + " and " + MAX_USERS);
        }
        this.seed = seed;
        this.people = users;
        this.merchants = users / 10;
        this.fraudAccounts = Math.max(50, users / 400);
        this.accountIds = IntStream.range(0, people + merchants + 2 * fraudAccounts)
                .mapToObj(i -> Seeds.id('a', seed, i))
                .toArray(String[]::new);

        SplittableRandom random = Seeds.stream(seed, "population");
        this.merchantCategories = new Category[merchants];
        for (int i = 0; i < merchants; i++) {
            merchantCategories[i] = Category.ofMerchant(random.nextInt(100));
        }
        this.activity = new byte[people];
        this.spending = new byte[people];
        this.deviceCounts = new byte[people];
        this.favouriteMerchants = new int[people][];
        this.friends = new int[people][];
        for (int user = 0; user < people; user++) {
            activity[user] = (byte) oneOf(random, 40, 45, 15);
            spending[user] = (byte) oneOf(random, 30, 50, 20);
            deviceCounts[user] = (byte) (1 + oneOf(random, 85, 13, 2));
            favouriteMerchants[user] = new int[random.nextInt(3, 9)];
            for (int i = 0; i < favouriteMerchants[user].length; i++) {
                favouriteMerchants[user][i] = popularMerchant(random);
            }
            friends[user] = new int[random.nextInt(2, 7)];
            for (int i = 0; i < friends[user].length; i++) {
                friends[user][i] = otherPerson(random, user);
            }
        }
        this.shops = random.ints(0, people).distinct().limit(people / 100).toArray();

        SplittableRandom history = Seeds.stream(seed, "profiles");
        this.userProfiles = new UserProfile[accountIds.length];
        this.payeeProfiles = new PayeeProfile[accountIds.length];
        drawProfiles(history);
    }

    /** Picks an index with the given percentages. */
    private static int oneOf(SplittableRandom random, int... percentages) {
        int left = random.nextInt(100);
        int index = 0;
        while (left >= percentages[index]) {
            left -= percentages[index++];
        }
        return index;
    }

    private void drawProfiles(SplittableRandom random) {
        for (int user = 0; user < people; user++) {
            int age = random.nextInt(MIN_DAYS_OLD, MAX_DAYS_OLD);
            int count = (int) Math.round(averagePerDay(user) * 30 * random.nextInt(80, 121) / 100);
            long total = 0;
            long max = 0;
            for (int i = 0; i < count; i++) {
                long paise = 100 * usualRupees(random, user, category(usualPayee(random, user)));
                total += paise;
                max = Math.max(max, paise);
            }
            userProfiles[user] = new UserProfile(age, count, total / count, max);
            payeeProfiles[user] = new PayeeProfile(age, random.nextInt(0, 11), false);
        }
        for (int shop : shops) {
            int age = random.nextInt(366, MAX_DAYS_OLD);
            userProfiles[shop] = withAge(userProfiles[shop], age);
            payeeProfiles[shop] = new PayeeProfile(age, random.nextInt(200, Math.min(1_500, people / 4) + 1), false);
        }
        for (int i = 0; i < merchants; i++) {
            int payers = switch (tierOf(i)) {
                case 0 -> random.nextInt(people / 10, people / 4);
                case 1 -> random.nextInt(people / 100, people / 50);
                default -> random.nextInt(20, 151);
            };
            payeeProfiles[people + i] = new PayeeProfile(random.nextInt(MIN_DAYS_OLD, MAX_DAYS_OLD), payers, true);
        }
        for (int i = 0; i < fraudAccounts; i++) {
            int age = random.nextInt(1, 15);
            int count = random.nextInt(0, 4);
            long average = count == 0 ? 0 : 100L * random.nextInt(100, 1_001);
            userProfiles[mule(i)] = new UserProfile(age, count, average, average * 3 / 2);
            payeeProfiles[mule(i)] = new PayeeProfile(age, random.nextInt(0, 4), false);
            userProfiles[newAccount(i)] = new UserProfile(random.nextInt(0, 4), 0, 0, 0);
        }
    }

    private static UserProfile withAge(UserProfile profile, int age) {
        return new UserProfile(age, profile.txnCount30d(), profile.avgAmount30dPaise(), profile.maxAmount30dPaise());
    }

    // Habits

    int people() {
        return people;
    }

    /** Payments of this user on one day. */
    int paymentsToday(SplittableRandom random, int user) {
        return switch (activity[user]) {
            case 0 -> random.nextInt(1, 3);
            case 1 -> random.nextInt(3, 6);
            default -> random.nextInt(6, 16);
        };
    }

    double averagePerDay(int user) {
        return switch (activity[user]) {
            case 0 -> 1.5;
            case 1 -> 4;
            default -> 10.5;
        };
    }

    /** A person, picked more often the more they pay. */
    int activePerson(SplittableRandom random) {
        while (true) {
            int user = random.nextInt(people);
            if (random.nextInt(21) < 2 * averagePerDay(user)) {
                return user;
            }
        }
    }

    int person(SplittableRandom random) {
        return random.nextInt(people);
    }

    int otherPerson(SplittableRandom random, int not) {
        int other = random.nextInt(people - 1);
        return other < not ? other : other + 1;
    }

    /** 80% someone from the favourites, 15% a merchant by popularity, 5% any other person. */
    int usualPayee(SplittableRandom random, int user) {
        int kind = random.nextInt(100);
        if (kind < 80) {
            int[] regular = favouriteMerchants[user];
            int pick = random.nextInt(regular.length + friends[user].length);
            return pick < regular.length ? regular[pick] : friends[user][pick - regular.length];
        }
        return kind < 95 ? popularMerchant(random) : otherPerson(random, user);
    }

    int friend(SplittableRandom random, int user) {
        return friends[user][random.nextInt(friends[user].length)];
    }

    /** Whole rupees: 90% in the user's usual range, 9% up to 3 times its top, 1% up to 10 times. */
    long usualRupees(SplittableRandom random, int user, Category category) {
        int halves = 1 << spending[user]; // spending level × 0.5, × 1 or × 2
        long low = (long) category.lowRupees * halves / 2;
        long high = (long) category.highRupees * halves / 2;
        int kind = random.nextInt(100);
        long rupees;
        if (kind < 90) {
            rupees = random.nextLong(low, high + 1);
        } else if (kind < 99) {
            rupees = random.nextLong(high, 3 * high + 1);
        } else {
            rupees = random.nextLong(3 * high, 10 * high + 1);
        }
        return Math.min(rupees, MAX_RUPEES);
    }

    boolean isFavourite(int user, int payee) {
        if (user >= people) {
            return false;
        }
        int[] known = isMerchant(payee) ? favouriteMerchants[user] : friends[user];
        for (int favourite : known) {
            if (favourite == payee) {
                return true;
            }
        }
        return false;
    }

    int deviceCount(int account) {
        return account < people ? deviceCounts[account] : 1;
    }

    // Accounts

    /** 40% of payments go to the biggest 0.5% of merchants, 40% to the next 10%, 20% to the rest. */
    int popularMerchant(SplittableRandom random) {
        int big = merchants / 200 + 1;
        int medium = merchants / 10;
        int index = switch (oneOf(random, 40, 40, 20)) {
            case 0 -> random.nextInt(big);
            case 1 -> big + random.nextInt(medium);
            default -> random.nextInt(big + medium, merchants);
        };
        return people + index;
    }

    private int tierOf(int merchantIndex) {
        int big = merchants / 200 + 1;
        return merchantIndex < big ? 0 : merchantIndex < big + merchants / 10 ? 1 : 2;
    }

    int popularMerchant(SplittableRandom random, List<Category> categories) {
        while (true) {
            int merchant = popularMerchant(random);
            if (categories.contains(category(merchant))) {
                return merchant;
            }
        }
    }

    int shop(SplittableRandom random) {
        return shops[random.nextInt(shops.length)];
    }

    int randomMule(SplittableRandom random) {
        return mule(random.nextInt(fraudAccounts));
    }

    /** Mule accounts in turn, so one is reused only after all others. */
    int mule(int turn) {
        return people + merchants + turn % fraudAccounts;
    }

    /** Accounts opened in the last three days, in turn. */
    int newAccount(int turn) {
        return people + merchants + fraudAccounts + turn % fraudAccounts;
    }

    boolean isMerchant(int account) {
        return account >= people && account < people + merchants;
    }

    Category category(int payee) {
        return isMerchant(payee) ? merchantCategories[payee - people] : Category.P2P;
    }

    UserProfile userProfile(int account) {
        return userProfiles[account];
    }

    // Outside view

    String accountId(int account) {
        return accountIds[account];
    }

    String deviceId(long device) {
        return Seeds.id('d', seed, device);
    }

    /** Everyone who can pay, in a fixed order. */
    public void forEachUser(BiConsumer<String, UserProfile> action) {
        forEach(userProfiles, action);
    }

    /** Everyone who can be paid, in a fixed order. */
    public void forEachPayee(BiConsumer<String, PayeeProfile> action) {
        forEach(payeeProfiles, action);
    }

    private <P> void forEach(P[] profiles, BiConsumer<String, P> action) {
        for (int i = 0; i < profiles.length; i++) {
            if (profiles[i] != null) {
                action.accept(accountIds[i], profiles[i]);
            }
        }
    }

    public ProfileSet profileSet(long version) {
        Map<String, UserProfile> users = new HashMap<>();
        Map<String, PayeeProfile> payees = new HashMap<>();
        forEachUser(users::put);
        forEachPayee(payees::put);
        return new ProfileSet(version, users, payees);
    }
}
