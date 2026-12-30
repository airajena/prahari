package io.github.airajena.prahari.core.counter;

import static io.github.airajena.prahari.core.Checkpoint.ADD_PAYEE;
import static io.github.airajena.prahari.core.Checkpoint.PAYMENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class CounterTableTest {

    private static final long T0 = 1_766_000_000_000_000L - (1_766_000_000_000_000L % 7_200_000_000L);
    private static final long SECOND = 1_000_000L;
    private static final long MINUTE = 60 * SECOND;
    private static final long HOUR = 60 * MINUTE;

    private static final CounterSpec COUNT_1H = spec(EntityType.USER, CounterKind.COUNT, Window.ONE_HOUR, PAYMENT);
    private static final CounterSpec SUM_24H = spec(EntityType.USER, CounterKind.SUM, Window.ONE_DAY, PAYMENT);
    private static final CounterSpec ADDS_24H = spec(EntityType.USER, CounterKind.COUNT, Window.ONE_DAY, ADD_PAYEE);

    private final CounterTable users = new CounterTable(EntityType.USER, List.of(COUNT_1H, SUM_24H, ADDS_24H), 4);
    private final long[] out = new long[3];

    @Test
    void readReturnsHistoryBeforeTheEventThenAddsIt() {
        users.readAndAdd(1L, T0, PAYMENT, 500, 0, out);
        assertThat(out).containsExactly(0, 0, 0);

        users.readAndAdd(1L, T0 + SECOND, PAYMENT, 700, 0, out);
        assertThat(out).containsExactly(1, 500, 0);

        users.readAndAdd(1L, T0 + 2 * SECOND, PAYMENT, 100, 0, out);
        assertThat(out).containsExactly(2, 1_200, 0);
    }

    @Test
    void eventsOnlyAddToCountersOfTheirCheckpoint() {
        users.readAndAdd(1L, T0, ADD_PAYEE, 0, 0, out);
        users.readAndAdd(1L, T0 + SECOND, ADD_PAYEE, 0, 0, out);
        users.readAndAdd(1L, T0 + 2 * SECOND, PAYMENT, 900, 0, out);
        assertThat(out).as("payment counters untouched, two payee adds").containsExactly(0, 0, 2);
    }

    @Test
    void keysAreIndependent() {
        users.readAndAdd(1L, T0, PAYMENT, 500, 0, out);
        users.readAndAdd(2L, T0 + SECOND, PAYMENT, 300, 0, out);
        assertThat(out).containsExactly(0, 0, 0);
        users.readAndAdd(1L, T0 + 2 * SECOND, PAYMENT, 1, 0, out);
        assertThat(out).containsExactly(1, 500, 0);
    }

    @Test
    void oldEventsLeaveTheWindow() {
        users.readAndAdd(1L, T0, PAYMENT, 500, 0, out);
        users.readAndAdd(1L, T0 + 2 * HOUR, PAYMENT, 300, 0, out);
        assertThat(out).as("1 h count expired, 24 h sum kept").containsExactly(0, 500, 0);

        users.readAndAdd(1L, T0 + 30 * HOUR, PAYMENT, 1, 0, out);
        assertThat(out).as("everything expired").containsExactly(0, 0, 0);
    }

    @Test
    void lateEventGoesIntoItsOwnBucket() {
        users.readAndAdd(1L, T0 + 30 * MINUTE, PAYMENT, 100, 0, out);
        users.readAndAdd(1L, T0 + 10 * MINUTE, PAYMENT, 200, 0, out); // 20 minutes late
        users.readAndAdd(1L, T0 + 65 * MINUTE, PAYMENT, 1, 0, out);
        // At 65 min the 1 h window covers buckets from 10 min onwards (5-minute buckets), so both
        // earlier events still count.
        assertThat(out[0]).isEqualTo(2);
        users.readAndAdd(1L, T0 + 72 * MINUTE, PAYMENT, 1, 0, out);
        // At 72 min the window starts at 15 min: the late event's bucket (10–15 min) has left.
        assertThat(out[0]).isEqualTo(2);
    }

    @Test
    void eventOlderThanTheWholeWindowIsDroppedAndCounted() {
        CounterSpec oneMinute = spec(EntityType.USER, CounterKind.COUNT, Window.ONE_MINUTE, PAYMENT);
        CounterTable table = new CounterTable(EntityType.USER, List.of(oneMinute), 1);
        long[] values = new long[1];
        table.readAndAdd(1L, T0 + 5 * MINUTE, PAYMENT, 0, 0, values);
        table.readAndAdd(1L, T0, PAYMENT, 0, 0, values); // 5 minutes late for a 1-minute window
        assertThat(table.outOfWindowDrops()).isEqualTo(1);
        table.readAndAdd(1L, T0 + 5 * MINUTE + SECOND, PAYMENT, 0, 0, values);
        assertThat(values[0]).as("dropped event not counted").isEqualTo(1);
    }

    @Test
    void distinctCountsDifferentPayersAcrossBuckets() {
        CounterSpec distinct = spec(EntityType.PAYEE, CounterKind.DISTINCT, Window.ONE_HOUR, PAYMENT);
        CounterTable payees = new CounterTable(EntityType.PAYEE, List.of(distinct), 1);
        long[] values = new long[1];
        long[] payers = {11L, 22L, 11L, 33L, 22L};
        for (int i = 0; i < payers.length; i++) {
            payees.readAndAdd(9L, T0 + i * 10 * MINUTE, PAYMENT, 100, payers[i], values);
        }
        payees.readAndAdd(9L, T0 + 50 * MINUTE + SECOND, PAYMENT, 100, 44L, values);
        assertThat(values[0]).isEqualTo(3);
    }

    @Test
    void distinctCounterSaturatesAtTheCapUntilTheSkippedBucketLeaves() {
        CounterSpec distinct = spec(EntityType.PAYEE, CounterKind.DISTINCT, Window.ONE_MINUTE, PAYMENT);
        CounterTable payees = new CounterTable(EntityType.PAYEE, List.of(distinct), 1, 3);
        long[] values = new long[1];
        for (long payer = 1; payer <= 4; payer++) {
            payees.readAndAdd(9L, T0 + payer, PAYMENT, 1, payer, values);
        }
        assertThat(payees.distinctSkips()).isEqualTo(1);

        long mask = payees.readAndAdd(9L, T0 + 10, PAYMENT, 1, 1L, values);
        assertThat(mask).isEqualTo(1L);
        assertThat(values[0]).as("saturated counters report the cap").isEqualTo(3);

        mask = payees.readAndAdd(9L, T0 + 2 * MINUTE, PAYMENT, 1, 5L, values);
        assertThat(mask).as("skipped bucket has left the window").isZero();
        assertThat(values[0]).isZero();
    }

    @Test
    void idleKeysAreEvictedAndTheirSlotsReused() {
        users.readAndAdd(1L, T0, PAYMENT, 500, 0, out);
        users.readAndAdd(2L, T0 + 25 * HOUR, PAYMENT, 300, 0, out);
        assertThat(users.sweep(10, T0 + 25 * HOUR)).as("not idle for 26 h yet").isZero();

        assertThat(users.sweep(10, T0 + 26 * HOUR + 1)).isEqualTo(1);
        assertThat(users.keyCount()).isEqualTo(1);

        users.readAndAdd(1L, T0 + 27 * HOUR, PAYMENT, 1, 0, out);
        assertThat(out).as("evicted key starts empty").containsExactly(0, 0, 0);
        assertThat(users.keyCount()).isEqualTo(2);
    }

    @Test
    void tableGrowsBeyondItsInitialCapacity() {
        for (long key = 0; key < 100; key++) {
            users.readAndAdd(key, T0, PAYMENT, key, 0, out);
        }
        for (long key = 0; key < 100; key++) {
            users.readAndAdd(key, T0 + SECOND, PAYMENT, 0, 0, out);
            assertThat(out).containsExactly(1, key, 0);
        }
        assertThat(users.keyCount()).isEqualTo(100);
    }

    /** A copy of a table this big takes some 100 ms, longer than any caller waits for its answer. */
    @Test
    void growingNeverCopiesTheKeysThatAreThere() {
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        java.util.SplittableRandom random = new java.util.SplittableRandom(1);
        long worst = 0;
        for (int i = 0; i < 100_000; i++) {
            long key = random.nextLong();
            long before = threads.getCurrentThreadAllocatedBytes();
            users.add(key, T0, PAYMENT, 1, 0);
            worst = Math.max(worst, threads.getCurrentThreadAllocatedBytes() - before);
        }
        assertThat(users.keyCount()).isEqualTo(100_000);
        assertThat(worst).as("most bytes that one event allocated").isBetween(1L, 200_000L);
    }

    @Test
    void theCapIsForDifferentPayersNotForHowOftenTheyCome() {
        CounterSpec distinct = spec(EntityType.PAYEE, CounterKind.DISTINCT, Window.ONE_HOUR, PAYMENT);
        CounterTable payees = new CounterTable(EntityType.PAYEE, List.of(distinct), 1, 3);
        long[] values = new long[1];
        for (int i = 0; i < 12; i++) {
            long mask = payees.readAndAdd(9L, T0 + i * 5 * MINUTE, PAYMENT, 1, 1 + i % 3, values);
            assertThat(mask).isZero();
        }
        assertThat(values[0]).isEqualTo(3);
        assertThat(payees.distinctSkips()).isZero();
    }

    @Test
    void payerSetsOfEvictedKeysAndDroppedCountersAreUsedAgain() {
        CounterSpec distinct = spec(EntityType.PAYEE, CounterKind.DISTINCT, Window.ONE_HOUR, PAYMENT);
        CounterSpec count = spec(EntityType.PAYEE, CounterKind.COUNT, Window.ONE_HOUR, PAYMENT);
        CounterTable payees = new CounterTable(EntityType.PAYEE, List.of(distinct, count), 1);
        long empty = payees.memoryBytes();
        payManyTo(payees, 1L, T0);
        long made = payees.distinctPoolMisses();
        assertThat(made).isPositive();
        assertThat(payees.memoryBytes()).isGreaterThan(empty + 1_000 * 16);

        assertThat(payees.sweep(1, T0 + 27 * HOUR)).isEqualTo(1);
        // Two keys that both start small: one alone would get the slot, and with it a set that was kept.
        payees.add(2L, T0 + 27 * HOUR, ADD_PAYEE, 0, 0);
        payManyTo(payees, 3L, T0 + 27 * HOUR);
        assertThat(payees.distinctPoolMisses()).as("after an eviction").isEqualTo(made);

        CounterTable later = payees.withSpecs(List.of(count)).withSpecs(List.of(count, distinct));
        later.add(3L, T0 + 27 * HOUR, ADD_PAYEE, 0, 0);
        payManyTo(later, 4L, T0 + 27 * HOUR);
        assertThat(later.distinctPoolMisses()).as("after a publish").isEqualTo(made);
    }

    private static void payManyTo(CounterTable payees, long payee, long time) {
        for (long payer = 1; payer <= 1_000; payer++) {
            payees.add(payee, time, PAYMENT, 1, payer);
        }
    }

    @Test
    void specsMustMatchTheTableEntity() {
        assertThatThrownBy(() -> new CounterTable(
                        EntityType.USER,
                        List.of(spec(EntityType.PAYEE, CounterKind.COUNT, Window.ONE_HOUR, PAYMENT)),
                        1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> spec(EntityType.USER, CounterKind.DISTINCT, Window.ONE_HOUR, PAYMENT))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static CounterSpec spec(
            EntityType entity, CounterKind kind, Window window, io.github.airajena.prahari.core.Checkpoint checkpoint) {
        return new CounterSpec(entity, kind, window, checkpoint);
    }
}
