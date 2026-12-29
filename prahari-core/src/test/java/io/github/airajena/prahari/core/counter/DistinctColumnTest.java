package io.github.airajena.prahari.core.counter;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

class DistinctColumnTest {

    private static final int NO_CAP = Integer.MAX_VALUE;

    /** The obvious way to do it: the newest bucket of every value, looked through every time. */
    private static final class Model {
        private final Map<Long, Long> newest = new HashMap<>();
        private long saturatedUntil = Long.MIN_VALUE;

        void advance(long head) {
            newest.values().removeIf(bucket -> bucket <= head - Window.BUCKETS);
        }

        boolean add(long value, long bucket, int cap) {
            if (!newest.containsKey(value) && newest.size() >= cap) {
                saturatedUntil = Math.max(saturatedUntil, bucket + Window.BUCKETS);
                return false;
            }
            newest.merge(value, bucket, Math::max);
            return true;
        }
    }

    @Property(tries = 300)
    void countsLikeTheModel(
            @ForAll long seed, @ForAll @IntRange(min = 1, max = 400) int values, @ForAll boolean capped) {
        Random random = new Random(seed);
        int cap = capped ? 1 + random.nextInt(values) : NO_CAP;
        PayerCells pool = new PayerCells(2);
        DistinctColumn column = new DistinctColumn(3);
        Model[] models = {new Model(), new Model(), new Model()};
        long[] heads = {1_000, 1_000, 1_000};
        for (int i = 0; i < 2_000; i++) {
            int slot = random.nextInt(3);
            if (random.nextInt(60) == 0) {
                long next = heads[slot] + 1 + random.nextInt(random.nextInt(4) == 0 ? 30 : 3);
                column.advance(slot, heads[slot], next, pool);
                models[slot].advance(next);
                heads[slot] = next;
            }
            long bucket = heads[slot] - (random.nextInt(4) == 0 ? random.nextInt(Window.BUCKETS) : 0);
            long value = random.nextInt(values); // 0 is a real value too
            assertThat(column.add(slot, value, bucket, heads[slot], cap, pool))
                    .as("seed %d, step %d", seed, i)
                    .isEqualTo(models[slot].add(value, bucket, cap));
            for (int s = 0; s < 3; s++) {
                assertThat(column.count(s)).as("seed %d, step %d", seed, i).isEqualTo(models[s].newest.size());
                assertThat(column.isSaturated(s, heads[s])).isEqualTo(models[s].saturatedUntil > heads[s]);
            }
        }
    }

    @Test
    void aRushOfPayersDoesNotKeepItsMemory() {
        PayerCells pool = new PayerCells(0);
        DistinctColumn column = new DistinctColumn(1);
        for (long value = 1; value <= 5_000; value++) {
            column.add(0, value, 100, 100, NO_CAP, pool);
        }
        column.add(0, 1, 101, 101, NO_CAP, pool);
        long made = pool.misses();
        column.advance(0, 101, 112, pool); // the rush leaves, value 1 stays
        assertThat(column.count(0)).isEqualTo(1);

        // The big array is free again, so another key can have it without a new one being made.
        long[] big = pool.take(8_192);
        assertThat(pool.misses()).isEqualTo(made);
        assertThat(big).containsOnly(0L);
    }

    @Test
    void theSamePayersDayAfterDayNeedNoNewArrays() {
        PayerCells pool = new PayerCells(1);
        DistinctColumn column = new DistinctColumn(1);
        long made = -1;
        for (long bucket = 0; bucket < 400; bucket++) {
            if (bucket > 0) {
                column.advance(0, bucket - 1, bucket, pool);
            }
            for (long i = 0; i < 50; i++) {
                column.add(0, bucket * 7 + i, bucket, bucket, NO_CAP, pool); // most stay, some are new
            }
            if (bucket == 100) {
                made = pool.misses();
            }
        }
        assertThat(pool.misses()).isEqualTo(made);
    }
}
