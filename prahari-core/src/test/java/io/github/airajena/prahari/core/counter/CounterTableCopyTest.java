package io.github.airajena.prahari.core.counter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.Checkpoint;
import java.util.List;
import java.util.Random;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import org.junit.jupiter.api.Test;

/** Moving keys to other shards after the shard count changed must not change what they count. */
class CounterTableCopyTest {

    private static final int SMALL_CAP = 6;

    private static final List<CounterSpec> SPECS = List.of(
            new CounterSpec(EntityType.PAYEE, CounterKind.COUNT, Window.values()[0], Checkpoint.PAYMENT),
            new CounterSpec(EntityType.PAYEE, CounterKind.SUM, Window.values()[1], Checkpoint.PAYMENT),
            new CounterSpec(EntityType.PAYEE, CounterKind.DISTINCT, Window.values()[1], Checkpoint.PAYMENT),
            new CounterSpec(EntityType.PAYEE, CounterKind.DISTINCT, Window.values()[2], Checkpoint.ADD_PAYEE));

    private static CounterTable table() {
        return new CounterTable(EntityType.PAYEE, SPECS, 2, SMALL_CAP);
    }

    @Property(tries = 200)
    void copiedKeysCountOnAsIfNothingHappened(@ForAll long seed) {
        Random random = new Random(seed);
        CounterTable untouched = table();
        CounterTable from = table();
        long now = 1_766_000_000_000_000L;
        long[] expected = new long[SPECS.size()];
        long[] actual = new long[SPECS.size()];
        CounterTable[] to = {table(), table(), table()};
        boolean copied = false;
        for (int i = 0; i < 600; i++) {
            if (i == 300) {
                from.copyKeysTo(key -> to[KeyHashing.shardOf(key, to.length)]);
                copied = true;
            }
            now += random.nextInt(50) == 0 ? random.nextLong(3_600_000_000L) : random.nextInt(10_000_000);
            long key = random.nextInt(8) - 4;
            Checkpoint checkpoint = Checkpoint.values()[random.nextInt(2)];
            long amount = random.nextInt(1_000);
            long payer = random.nextInt(12);
            CounterTable table = copied ? to[KeyHashing.shardOf(key, to.length)] : from;
            long expectedMask = untouched.readAndAdd(key, now, checkpoint, amount, payer, expected);
            long mask = table.readAndAdd(key, now, checkpoint, amount, payer, actual);
            assertThat(actual).as("seed %d, event %d", seed, i).isEqualTo(expected);
            assertThat(mask).as("seed %d, event %d", seed, i).isEqualTo(expectedMask);
        }
    }

    @Property(tries = 100)
    void addingWithoutReadingLeavesTheSameCounters(@ForAll long seed) {
        Random random = new Random(seed);
        CounterTable reading = table();
        CounterTable adding = table();
        long now = 1_766_000_000_000_000L;
        long[] expected = new long[SPECS.size()];
        long[] actual = new long[SPECS.size()];
        for (int i = 0; i < 400; i++) {
            now += random.nextInt(50) == 0 ? random.nextLong(3_600_000_000L) : random.nextInt(10_000_000);
            long key = random.nextInt(3);
            long payer = random.nextInt(12);
            long mask = reading.readAndAdd(key, now, Checkpoint.PAYMENT, 5, payer, expected);
            if (random.nextInt(10) > 0) {
                adding.add(key, now, Checkpoint.PAYMENT, 5, payer);
            } else {
                assertThat(adding.readAndAdd(key, now, Checkpoint.PAYMENT, 5, payer, actual))
                        .isEqualTo(mask);
                assertThat(actual).as("seed %d, event %d", seed, i).isEqualTo(expected);
            }
        }
    }

    @Test
    void aTableThatKeepsOtherCountersOrHasTheKeyIsRefused() {
        CounterTable from = table();
        from.add(1, 1_766_000_000_000_000L, Checkpoint.PAYMENT, 5, 7);
        CounterTable other = new CounterTable(EntityType.PAYEE, SPECS.subList(0, 1), 2);
        assertThatThrownBy(() -> from.copyKeysTo(key -> other)).isInstanceOf(IllegalArgumentException.class);
        CounterTable same = table();
        from.copyKeysTo(key -> same);
        assertThatThrownBy(() -> from.copyKeysTo(key -> same)).isInstanceOf(IllegalArgumentException.class);
    }
}
