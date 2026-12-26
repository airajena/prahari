package io.github.airajena.prahari.core.shard;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.Window;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.shard.ShardRequest.Reply;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Switching counters on a publish (06 §4.4), and shard failures (FM-SHD-1, FM-SHD-5). */
class ShardLayoutAndFailureTest {

    private static final long T0 = 1_766_000_000_000_000L;
    private static final CounterSpec COUNT = spec(CounterKind.COUNT, Window.ONE_DAY);
    private static final CounterSpec SUM = spec(CounterKind.SUM, Window.ONE_DAY);
    private static final CounterSpec COUNT_1H = spec(CounterKind.COUNT, Window.ONE_HOUR);

    private static CounterSpec spec(CounterKind kind, Window window) {
        return new CounterSpec(EntityType.USER, kind, window, Checkpoint.PAYMENT);
    }

    private static CounterLayout layout(CounterSpec... specs) {
        return new CounterLayout(List.of(specs));
    }

    private static Shard shard(CounterLayout layout, FaultHooks hooks) {
        return new Shard(0, layout, QueueType.DEFAULT.create(16), hooks);
    }

    private static ShardRequest message(long version, CounterLayout layout) {
        return new ShardRequest(version, layout)
                .event(T0, Checkpoint.PAYMENT, 100, 1)
                .addKey(EntityType.USER, 42);
    }

    private static ShardRequest step(Shard shard, long version, CounterLayout layout) {
        ShardRequest r = message(version, layout);
        assertThat(shard.offer(r)).isTrue();
        shard.processOne();
        return r;
    }

    @Test
    void switchesOnTheFirstMessageWithANewerVersion() {
        CounterLayout one = layout(COUNT, SUM);
        CounterLayout two = layout(COUNT_1H, COUNT);
        Shard shard = shard(one, FaultHooks.NONE);
        step(shard, 1, one);
        step(shard, 1, one);

        ShardRequest first = step(shard, 2, two);
        assertThat(first.value(0, 0)).as("new counter starts cold").isZero();
        assertThat(first.value(0, 1)).as("kept counter continues").isEqualTo(2);

        ShardRequest second = step(shard, 2, two);
        assertThat(second.value(0, 0)).isEqualTo(1);
        assertThat(second.value(0, 1)).isEqualTo(3);
        assertThat(second.shardSeq()).isEqualTo(4);
    }

    @Test
    void anOlderRequestAfterTheSwitchGetsItsOwnOrderAndZeroForDroppedCounters() {
        CounterLayout one = layout(COUNT, SUM);
        CounterLayout two = layout(COUNT_1H, COUNT);
        Shard shard = shard(one, FaultHooks.NONE);
        step(shard, 1, one);
        step(shard, 2, two);

        ShardRequest late = step(shard, 1, one);
        assertThat(late.value(0, 0)).as("count, still kept").isEqualTo(2);
        assertThat(late.value(0, 1)).as("sum, dropped").isZero();

        ShardRequest next = step(shard, 2, two);
        assertThat(next.value(0, 0))
                .as("the late event was counted, layout unchanged")
                .isEqualTo(2);
    }

    @Test
    void aCounterRemovedAndAddedBackStartsCold() {
        Shard shard = shard(layout(COUNT, SUM), FaultHooks.NONE);
        step(shard, 1, layout(COUNT, SUM));
        step(shard, 2, layout(COUNT));
        ShardRequest back = step(shard, 3, layout(COUNT, SUM));
        assertThat(back.value(0, 0)).isEqualTo(2);
        assertThat(back.value(0, 1)).isZero();
    }

    @Test
    void droppingEveryCounterOfAnEntityFreesItsKeys() {
        Shard shard = shard(layout(COUNT), FaultHooks.NONE);
        step(shard, 1, layout(COUNT));
        assertThat(shard.keyCount()).isEqualTo(1);
        ShardRequest none = step(shard, 2, layout());
        assertThat(shard.keyCount()).isZero();
        assertThat(none.reply()).isEqualTo(Reply.OK);
    }

    @Test
    void anExceptionBeforeAnyUpdateFailsOnlyThatMessage() {
        AtomicReference<RuntimeException> poison = new AtomicReference<>(new IllegalStateException("poison"));
        Shard shard = shard(layout(COUNT), new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                RuntimeException e = poison.getAndSet(null);
                if (e != null) {
                    throw e;
                }
            }
        });
        ShardRequest failed = step(shard, 1, layout(COUNT));
        assertThat(failed.reply()).isEqualTo(Reply.ERROR);
        assertThat(shard.lastError()).hasMessage("poison");
        assertThat(shard.shardSeq()).isZero();

        ShardRequest next = step(shard, 1, layout(COUNT));
        assertThat(next.reply()).isEqualTo(Reply.OK);
        assertThat(next.value(0, 0)).as("the failed message was not counted").isZero();
    }

    @Test
    void aDeadShardAnswersEveryoneWaitingAndRefusesNewMessages() {
        Shard shard = shard(layout(COUNT), new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                throw new StackOverflowError("injected");
            }
        });
        ShardRequest[] waiting = new ShardRequest[5];
        for (int i = 0; i < waiting.length; i++) {
            waiting[i] = message(1, layout(COUNT));
            shard.offer(waiting[i]);
        }
        shard.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        for (ShardRequest r : waiting) {
            assertThat(r.await(deadline)).isTrue();
            assertThat(r.reply()).isEqualTo(Reply.DEAD);
            assertThat(r.shardSeq()).isEqualTo(-1);
        }
        assertThat(shard.isAlive()).isFalse();
        assertThat(shard.failure()).isInstanceOf(StackOverflowError.class);
        assertThat(shard.offer(message(1, layout(COUNT)))).isFalse();
        shard.close();
    }
}
