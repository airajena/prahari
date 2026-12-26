package io.github.airajena.prahari.core.counter;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A rule-set publish changes a table's counters while it holds data (06 §4.4). */
class CounterTableLayoutChangeTest {

    private static final long T0 = 1_766_000_000_000_000L;

    private static List<CounterSpec> allPayeeSpecs() {
        List<CounterSpec> all = new ArrayList<>();
        for (CounterKind kind : CounterKind.values()) {
            for (Window window : Window.values()) {
                for (Checkpoint checkpoint : Checkpoint.values()) {
                    all.add(new CounterSpec(EntityType.PAYEE, kind, window, checkpoint));
                }
            }
        }
        return all;
    }

    /**
     * After a random change, a kept counter must match a table that always had it, and a new counter
     * must match a table that saw only the events after the change.
     */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10})
    void keptCountersContinueAndNewOnesStartCold(long seed) {
        Random random = new Random(seed);
        List<CounterSpec> all = allPayeeSpecs();
        List<CounterSpec> before = randomSubset(all, random);
        List<CounterSpec> after = randomSubset(all, random);

        CounterTable changing = new CounterTable(EntityType.PAYEE, before, 2, 40);
        CounterTable always = new CounterTable(EntityType.PAYEE, all, 2, 40);
        CounterTable onlyAfter = new CounterTable(EntityType.PAYEE, all, 2, 40);

        long micros = T0;
        long[] got = new long[all.size()];
        long[] expectedKept = new long[all.size()];
        long[] expectedNew = new long[all.size()];
        for (int i = 0; i < 6_000; i++) {
            if (i == 3_000) {
                changing = changing.withSpecs(after);
            }
            micros += random.nextInt(4_000_000);
            long key = random.nextInt(12);
            Checkpoint checkpoint = Checkpoint.values()[random.nextInt(2)];
            long amount = random.nextInt(10_000);
            long payer = random.nextInt(60);

            long mask = changing.readAndAdd(key, micros, checkpoint, amount, payer, got);
            long keptMask = always.readAndAdd(key, micros, checkpoint, amount, payer, expectedKept);
            if (i < 3_000) {
                continue;
            }
            long newMask = onlyAfter.readAndAdd(key, micros, checkpoint, amount, payer, expectedNew);
            for (int s = 0; s < after.size(); s++) {
                CounterSpec spec = after.get(s);
                int at = all.indexOf(spec);
                boolean kept = before.contains(spec);
                assertThat(got[s])
                        .as("event %d, %s, kept=%s", i, spec, kept)
                        .isEqualTo(kept ? expectedKept[at] : expectedNew[at]);
                assertThat((mask >>> s) & 1)
                        .as("saturated: event %d, %s, kept=%s", i, spec, kept)
                        .isEqualTo(((kept ? keptMask : newMask) >>> at) & 1);
            }
        }
    }

    private static List<CounterSpec> randomSubset(List<CounterSpec> all, Random random) {
        List<CounterSpec> shuffled = new ArrayList<>(all);
        Collections.shuffle(shuffled, random);
        return List.copyOf(shuffled.subList(0, 1 + random.nextInt(all.size() - 1)));
    }
}
