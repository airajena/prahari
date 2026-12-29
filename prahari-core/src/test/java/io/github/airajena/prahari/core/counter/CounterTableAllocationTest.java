package io.github.airajena.prahari.core.counter;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import java.lang.management.ManagementFactory;
import org.junit.jupiter.api.Test;

/**
 * NFR-7: in steady state (keys already present, payer sets warm), {@code readAndAdd} must allocate
 * nothing, so the garbage collector has no reason to pause a shard.
 */
class CounterTableAllocationTest {

    private static final long T0 = 1_766_000_000_000_000L;
    private static final int KEYS = 1_000;
    private static final int PAYERS = 50;

    @Test
    void readAndAddAllocatesNothingInSteadyState() {
        com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        CounterTable table = new CounterTable(EntityType.PAYEE, CounterTablePropertiesTest.allPayeeSpecs(), KEYS * 2);
        long[] out = new long[table.specs().size()];

        // Warm-up covers more than 24 h of event time, so every window (including the 24 h one)
        // has filled all 12 buckets and the free lists hold every array steady state needs.
        long time = run(table, out, T0, 400_000);

        long before = threads.getCurrentThreadAllocatedBytes();
        run(table, out, time, 200_000);
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;

        assertThat(allocated).as("bytes allocated by 200,000 readAndAdd calls").isZero();
    }

    private static long run(CounterTable table, long[] out, long start, int events) {
        long time = start;
        for (int i = 0; i < events; i++) {
            time += 500_000; // 0.5 s: buckets keep rolling over, so sets are released and reused
            long key = (i * 7919L) % KEYS;
            long payer = (i * 31L) % PAYERS;
            Checkpoint checkpoint = (i & 7) == 0 ? Checkpoint.ADD_PAYEE : Checkpoint.PAYMENT;
            table.readAndAdd(key, time, checkpoint, 100, payer, out);
        }
        return time;
    }
}
