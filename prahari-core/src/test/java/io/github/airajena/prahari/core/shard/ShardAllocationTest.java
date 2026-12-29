package io.github.airajena.prahari.core.shard;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.queue.QueueType;
import java.lang.management.ManagementFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * NFR-7: one turn of the shard loop (take a message, read and add four keys, reply, sweep) must
 * allocate nothing in steady state, so the shard thread never gives the garbage collector work.
 */
class ShardAllocationTest {

    private static final long T0 = 1_766_000_000_000_000L;
    private static final int KEYS = 1_000;
    private static final int PAYERS = 50;

    @ParameterizedTest
    @EnumSource(QueueType.class)
    void shardLoopAllocatesNothingPerMessage(QueueType type) {
        com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        CounterLayout layout = Layouts.full();
        Shard shard = new Shard(0, layout, type.create(16));
        ShardRequest request = new ShardRequest(0, layout);

        // Warm-up spans more than 24 h of event time so every window and the set pool reach steady state.
        long time = run(shard, request, T0, 400_000);

        long before = threads.getCurrentThreadAllocatedBytes();
        run(shard, request, time, 200_000);
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;

        assertThat(allocated)
                .as("bytes allocated by 200,000 shard loop turns (%s)", type)
                .isZero();
        assertThat(shard.stats().messages())
                .as("the numbers for metrics were kept")
                .isEqualTo(600_000);
    }

    private static long run(Shard shard, ShardRequest request, long start, int events) {
        long time = start;
        for (int i = 0; i < events; i++) {
            time += 500_000;
            long key = (i * 7919L) % KEYS;
            Checkpoint checkpoint = (i & 7) == 0 ? Checkpoint.ADD_PAYEE : Checkpoint.PAYMENT;
            request.event(time, checkpoint, 100, (i * 31L) % PAYERS)
                    .addKey(EntityType.USER, key)
                    .addKey(EntityType.DEVICE, key + 1)
                    .addKey(EntityType.PAYEE, key + 2)
                    .addKey(EntityType.PAIR, key + 3);
            shard.offer(request);
            shard.processOne(); // the message
            shard.processOne(); // empty queue: an idle sweep step
        }
        return time;
    }
}
