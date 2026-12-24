package io.github.airajena.prahari.core.shard;

import static io.github.airajena.prahari.core.shard.Layouts.USER_COUNT_24H;
import static io.github.airajena.prahari.core.shard.Layouts.USER_SUM_24H;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import io.github.airajena.prahari.core.queue.QueueType;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Many request threads hammer one hot key at once.
 *
 * <p>All events share one timestamp, so each event's "count before" must equal the number of
 * events the shard applied before it, which is exactly {@code shardSeq - 1}. If any two events
 * ever interleaved inside read-then-add, two replies would see the same count and this fails. The
 * test also checks that the {@code shardSeq} values are exactly 1..N with no gaps or repeats.
 */
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class ShardConcurrencyTest {

    private static final long T0 = 1_766_000_000_000_000L;
    private static final long HOT_USER = KeyHashing.user("hot");
    private static final int THREADS = 8;
    private static final int PER_THREAD = 25_000;
    private static final long AMOUNT = 250;

    @ParameterizedTest
    @EnumSource(QueueType.class)
    void hotKeyGetsExactTotalsAndGapFreeShardSeq(QueueType type) throws Exception {
        try (Shard shard = new Shard(0, Layouts.userOnly(), type.create(256), Shard.defaultIdleStrategy())) {
            shard.start();
            List<long[]> replies = hammer(r -> {
                while (!shard.offer(r)) {
                    Thread.onSpinWait();
                }
                if (!r.await(System.nanoTime() + TimeUnit.SECONDS.toNanos(30))) {
                    throw new AssertionError("no reply");
                }
            });
            checkExact(replies);
            assertThat(shard.isAlive()).isTrue();
        }
    }

    @Test
    void lockingStoreIsExactToo() throws Exception {
        LockingCounterStore store = new LockingCounterStore(4, Layouts.userOnly());
        int stripe = store.stripeOf(HOT_USER);
        checkExact(hammer(r -> store.apply(stripe, r)));
    }

    @Test
    void manyKeysAcrossShardsEachGetExactCounts() throws Exception {
        int keys = 500;
        long[] hashes = new long[keys];
        for (int k = 0; k < keys; k++) {
            hashes[k] = KeyHashing.user("U" + k);
        }
        try (ShardGroup group =
                new ShardGroup(4, Layouts.userOnly(), QueueType.PRAHARI_RING, 256, Shard::defaultIdleStrategy)) {
            group.start();
            List<Thread> threads = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                threads.add(Thread.ofVirtual().start(() -> {
                    ShardRequest r = new ShardRequest(2);
                    for (int i = 0; i < 10_000; i++) {
                        long key = hashes[i % keys];
                        r.event(T0, Checkpoint.PAYMENT, 1, 0).addKey(EntityType.USER, key);
                        Shard shard = group.shard(group.shardOf(key));
                        while (!shard.offer(r)) {
                            Thread.onSpinWait();
                        }
                        r.await(Long.MAX_VALUE);
                    }
                }));
            }
            for (Thread t : threads) {
                t.join();
            }

            ShardRequest probe = new ShardRequest(2);
            for (long key : hashes) {
                probe.event(T0, Checkpoint.PAYMENT, 1, 0).addKey(EntityType.USER, key);
                group.shard(group.shardOf(key)).offer(probe);
                probe.await(Long.MAX_VALUE);
                assertThat(probe.value(0, USER_COUNT_24H)).isEqualTo(THREADS * 10_000L / keys);
            }
        }
    }

    /** Runs THREADS virtual threads, each sending PER_THREAD events; returns {shardSeq, count, sum} per reply. */
    private static List<long[]> hammer(Consumer<ShardRequest> send) throws InterruptedException {
        ConcurrentLinkedQueue<long[]> replies = new ConcurrentLinkedQueue<>();
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) {
            threads.add(Thread.ofVirtual().start(() -> {
                ShardRequest r = new ShardRequest(2);
                for (int i = 0; i < PER_THREAD; i++) {
                    r.event(T0, Checkpoint.PAYMENT, AMOUNT, 0).addKey(EntityType.USER, HOT_USER);
                    send.accept(r);
                    replies.add(new long[] {r.shardSeq(), r.value(0, USER_COUNT_24H), r.value(0, USER_SUM_24H)});
                }
            }));
        }
        for (Thread t : threads) {
            t.join();
        }
        return new ArrayList<>(replies);
    }

    private static void checkExact(List<long[]> replies) {
        int total = THREADS * PER_THREAD;
        assertThat(replies).hasSize(total);
        boolean[] seen = new boolean[total + 1];
        for (long[] reply : replies) {
            long seq = reply[0];
            assertThat(seq).isBetween(1L, (long) total);
            assertThat(seen[(int) seq]).as("shardSeq %d repeated", seq).isFalse();
            seen[(int) seq] = true;
            assertThat(reply[1]).as("count before event %d", seq).isEqualTo(seq - 1);
            assertThat(reply[2]).as("sum before event %d", seq).isEqualTo((seq - 1) * AMOUNT);
        }
    }
}
