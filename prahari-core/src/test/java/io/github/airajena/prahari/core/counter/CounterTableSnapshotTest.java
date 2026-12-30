package io.github.airajena.prahari.core.counter;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.shard.CounterLayout;
import io.github.airajena.prahari.core.snapshot.SnapshotInput;
import io.github.airajena.prahari.core.snapshot.SnapshotOutput;
import io.github.airajena.prahari.core.snapshot.TestSnapshots;
import java.util.List;
import java.util.Random;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;

/** A snapshot shows the table as it was at its start, whatever happens while it is copied. */
class CounterTableSnapshotTest {

    private static final int SMALL_CAP = 6;

    private static final List<CounterSpec> SPECS = List.of(
            new CounterSpec(EntityType.PAYEE, CounterKind.COUNT, Window.ONE_MINUTE, Checkpoint.PAYMENT),
            new CounterSpec(EntityType.PAYEE, CounterKind.SUM, Window.ONE_HOUR, Checkpoint.PAYMENT),
            new CounterSpec(EntityType.PAYEE, CounterKind.DISTINCT, Window.ONE_HOUR, Checkpoint.PAYMENT),
            new CounterSpec(EntityType.PAYEE, CounterKind.DISTINCT, Window.ONE_DAY, Checkpoint.ADD_PAYEE));

    /** The same random events, for as many tables as needed. */
    private static final class Events {
        private final Random random;
        private final int keys;
        private long now = 1_766_000_000_000_000L;
        private long key;
        private Checkpoint checkpoint;
        private long amount;
        private long payer;

        Events(Random random) {
            this.random = random;
            this.keys = random.nextBoolean() ? 40 : 3_000; // one page, or many
        }

        void next() {
            now += random.nextInt(200) == 0 ? random.nextLong(9 * 3_600_000_000L) : random.nextInt(2_000_000);
            key = random.nextInt(3) == 0 ? random.nextInt(5) : random.nextInt(keys) * 0x9E3779B97F4A7C15L;
            checkpoint = Checkpoint.values()[random.nextInt(2)];
            amount = random.nextInt(1_000);
            payer = random.nextInt(12);
        }

        long applyTo(CounterTable table, long[] out) {
            return table.readAndAdd(key, now, checkpoint, amount, payer, out);
        }
    }

    private static CounterTable table() {
        return new CounterTable(EntityType.PAYEE, SPECS, 1, SMALL_CAP);
    }

    @Property(tries = 150)
    void aRestoredTableCountsOnFromTheStartOfTheSnapshot(@ForAll long seed) {
        Random random = new Random(seed);
        Events events = new Events(random);
        CounterTable live = table();
        CounterTable frozen = table();
        long[] ignored = new long[SPECS.size()];
        for (int i = random.nextInt(6_000); i > 0; i--) {
            events.next();
            events.applyTo(live, ignored);
            events.applyTo(frozen, ignored);
        }

        SnapshotOutput out = TestSnapshots.output(1, 1, 0);
        out.begin(1, events.now, 1, new CounterLayout(SPECS), List.of(0, 0, live.keyCount(), 0));
        live.startSnapshot(out);
        long keysAtStart = live.keyCount();
        Events during = new Events(new Random(~seed));
        during.now = events.now;
        boolean copying = true;
        while (copying) {
            for (int i = random.nextInt(60); i > 0; i--) {
                during.next();
                during.applyTo(live, ignored);
            }
            if (random.nextInt(4) == 0) {
                live.sweep(300, during.now);
            }
            copying = live.snapshotStep();
        }
        out.room(1).put((byte) 0);
        out.finish();

        SnapshotInput in = TestSnapshots.input(out);
        CounterTable restored = table();
        for (byte entity = in.getByte(); entity != 0; entity = in.getByte()) {
            assertThat(entity).isEqualTo(EntityType.PAYEE.code());
            restored.loadPage(in);
        }
        assertThat(restored.keyCount()).as("keys at the start").isEqualTo(keysAtStart);
        long[] expected = new long[SPECS.size()];
        long[] actual = new long[SPECS.size()];
        for (int i = 0; i < 3_000; i++) {
            events.next();
            long expectedMask = events.applyTo(frozen, expected);
            assertThat(events.applyTo(restored, actual))
                    .as("seed %d, event %d", seed, i)
                    .isEqualTo(expectedMask);
            assertThat(actual).as("seed %d, event %d", seed, i).isEqualTo(expected);
        }
    }
}
