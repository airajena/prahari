package io.github.airajena.prahari.core.shard;

import static io.github.airajena.prahari.core.shard.Layouts.USER_COUNT_24H;
import static io.github.airajena.prahari.core.shard.Layouts.USER_SUM_24H;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import io.github.airajena.prahari.core.queue.QueueType;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Single-step tests: no shard thread, the test calls {@link Shard#processOne} itself. */
class ShardTest {

    private static final long T0 = 1_766_000_000_000_000L;
    private static final long USER = KeyHashing.user("U1");

    private final Shard shard = new Shard(3, Layouts.full(), QueueType.PRAHARI_RING.create(16));

    private ShardRequest request() {
        return new ShardRequest(0, Layouts.full());
    }

    @Test
    void repliesWithValuesBeforeTheEventAndAGapFreeShardSeq() {
        for (int i = 0; i < 5; i++) {
            ShardRequest r =
                    request().event(T0 + i, Checkpoint.PAYMENT, 1_000, 7).addKey(EntityType.USER, USER);
            assertThat(shard.offer(r)).isTrue();
            assertThat(shard.processOne()).isTrue();

            assertThat(r.isDone()).isTrue();
            assertThat(r.shardId()).isEqualTo(3);
            assertThat(r.shardSeq()).isEqualTo(i + 1);
            assertThat(r.value(0, USER_COUNT_24H)).isEqualTo(i);
            assertThat(r.value(0, USER_SUM_24H)).isEqualTo(i * 1_000L);
        }
        assertThat(shard.shardSeq()).isEqualTo(5);
    }

    @Test
    void oneMessageReadsAndAddsEveryKeyWithOneShardSeq() {
        long payee = KeyHashing.payee("P9");
        long pair = KeyHashing.pair("U1", "P9");
        for (int payer = 0; payer < 3; payer++) {
            ShardRequest r = request()
                    .event(T0, Checkpoint.PAYMENT, 500, KeyHashing.user("payer" + payer))
                    .addKey(EntityType.USER, USER)
                    .addKey(EntityType.PAYEE, payee)
                    .addKey(EntityType.PAIR, pair);
            shard.offer(r);
            shard.processOne();

            assertThat(r.shardSeq()).isEqualTo(payer + 1);
            assertThat(r.value(0, USER_COUNT_24H)).isEqualTo(payer);
            assertThat(r.value(1, 1)).as("distinct payers 1h").isEqualTo(payer);
            assertThat(r.value(2, 1)).as("pair sum 24h").isEqualTo(payer * 500L);
        }
        assertThat(shard.keyCount()).isEqualTo(3);
    }

    @Test
    void emptyQueueStepReportsNoWork() {
        assertThat(shard.processOne()).isFalse();
        assertThat(shard.shardSeq()).isZero();
    }

    @Test
    void fullShardQueueRejectsOffer() {
        Shard tiny = new Shard(0, Layouts.userOnly(), QueueType.JCTOOLS.create(2));
        assertThat(tiny.offer(new ShardRequest(0, Layouts.userOnly()))).isTrue();
        assertThat(tiny.offer(new ShardRequest(0, Layouts.userOnly()))).isTrue();
        assertThat(tiny.offer(new ShardRequest(0, Layouts.userOnly()))).isFalse();
    }

    @Test
    void requestHoldsAtMostOneKeyPerEntityType() {
        ShardRequest r = request().event(T0, Checkpoint.PAYMENT, 1, 1);
        for (int i = 0; i < ShardRequest.MAX_KEYS; i++) {
            r.addKey(EntityType.USER, i);
        }
        assertThatThrownBy(() -> r.addKey(EntityType.USER, 99)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void awaitTimesOutWhenNoShardAnswers() {
        ShardRequest r = request().event(T0, Checkpoint.PAYMENT, 1, 1).addKey(EntityType.USER, USER);
        shard.offer(r);
        assertThat(r.await(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5)))
                .isFalse();
        assertThat(r.shardSeq()).isEqualTo(-1);
    }

    @Test
    void ownerThreadAnswersAndCloseDrainsTheQueue() {
        Shard live = new Shard(1, Layouts.userOnly(), QueueType.PRAHARI_RING.create(64));
        live.start();
        assertThat(live.isAlive()).isTrue();

        ShardRequest first = new ShardRequest(0, Layouts.userOnly())
                .event(T0, Checkpoint.PAYMENT, 10, 1)
                .addKey(EntityType.USER, USER);
        live.offer(first);
        assertThat(first.await(System.nanoTime() + TimeUnit.SECONDS.toNanos(5))).isTrue();
        assertThat(first.shardSeq()).isEqualTo(1);

        ShardRequest[] queued = new ShardRequest[20];
        for (int i = 0; i < queued.length; i++) {
            queued[i] = new ShardRequest(0, Layouts.userOnly())
                    .event(T0, Checkpoint.PAYMENT, 10, 1)
                    .addKey(EntityType.USER, USER);
            live.offer(queued[i]);
        }
        live.close();

        assertThat(queued).allMatch(ShardRequest::isDone);
        assertThat(live.shardSeq()).isEqualTo(21);
        assertThat(live.isAlive()).isFalse();
        assertThat(live.failure()).isNull();
    }

    /**
     * A quiet shard parks for up to 10 ms at a time. The sender must wake it; otherwise the typical
     * answer would take several milliseconds.
     */
    @Test
    void aParkedShardIsWokenByTheNextMessage() throws InterruptedException {
        Shard quiet = new Shard(1, Layouts.userOnly(), QueueType.PRAHARI_RING.create(64));
        quiet.start();
        long[] nanos = new long[51];
        for (int i = 0; i < nanos.length; i++) {
            Thread.sleep(2);
            ShardRequest r = new ShardRequest(0, Layouts.userOnly())
                    .event(T0, Checkpoint.PAYMENT, 10, 1)
                    .addKey(EntityType.USER, USER);
            long from = System.nanoTime();
            quiet.offer(r);
            assertThat(r.await(from + TimeUnit.SECONDS.toNanos(5))).isTrue();
            nanos[i] = System.nanoTime() - from;
        }
        quiet.close();
        Arrays.sort(nanos);
        assertThat(nanos[nanos.length / 2]).as("median round trip").isLessThan(TimeUnit.MILLISECONDS.toNanos(3));
    }

    @Test
    void groupRoutesByUnsignedHashModN() {
        try (ShardGroup group = new ShardGroup(4, Layouts.userOnly(), QueueType.JCTOOLS, 64)) {
            assertThat(group.size()).isEqualTo(4);
            assertThat(group.shardOf(USER)).isEqualTo(KeyHashing.shardOf(USER, 4));
            assertThat(group.shardOf(-1L)).isEqualTo(Long.remainderUnsigned(-1L, 4));
            assertThat(ShardGroup.defaultShardCount()).isGreaterThanOrEqualTo(2);
        }
    }
}
