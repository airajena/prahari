package io.github.airajena.prahari.core.shard;

import static io.github.airajena.prahari.core.counter.CounterKind.COUNT;
import static io.github.airajena.prahari.core.counter.CounterKind.DISTINCT;
import static io.github.airajena.prahari.core.counter.EntityType.PAYEE;
import static io.github.airajena.prahari.core.counter.EntityType.USER;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.Window;
import io.github.airajena.prahari.core.queue.QueueType;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

/** What a shard tells about itself, for metrics. */
class ShardStatsTest {

    private static final long T0 = 1_766_000_000_000_000L;
    private static final long HOUR = 3_600_000_000L;

    private static final CounterLayout PAYEES = new CounterLayout(List.of(
            new CounterSpec(USER, COUNT, Window.ONE_HOUR, Checkpoint.PAYMENT),
            new CounterSpec(PAYEE, DISTINCT, Window.ONE_HOUR, Checkpoint.PAYMENT)));
    private static final CounterLayout USERS =
            new CounterLayout(List.of(new CounterSpec(USER, COUNT, Window.ONE_HOUR, Checkpoint.PAYMENT)));

    private static final CounterLayout USERS_BY_DAY =
            new CounterLayout(List.of(new CounterSpec(USER, COUNT, Window.ONE_DAY, Checkpoint.PAYMENT)));

    private static Shard shard(FaultHooks hooks) {
        return new Shard(0, PAYEES, QueueType.DEFAULT.create(16), hooks);
    }

    private static void step(Shard shard, long version, CounterLayout layout, long time, long user) {
        shard.offer(new ShardRequest(version, layout)
                .event(time, Checkpoint.PAYMENT, 100, 1 + user) // 0 would mean many payers
                .addKey(USER, user)
                .addKey(PAYEE, 1));
        shard.processOne();
    }

    @Test
    void itsNumbersAreThereWhenItHasNothingToDo() {
        Shard shard = shard(FaultHooks.NONE);
        for (int i = 0; i < 5; i++) {
            step(shard, 1, PAYEES, T0, i);
        }
        shard.processOne();

        ShardStats stats = shard.stats();
        assertThat(stats.messages()).isEqualTo(5);
        assertThat(stats.sequence()).isEqualTo(5);
        assertThat(stats.keys()).isEqualTo(6);
        assertThat(stats.errors()).isZero();
        assertThat(LongStream.of(stats.serviceNanos().counts()).sum()).isEqualTo(5);
        assertThat(stats.serviceNanos().sum()).isPositive();
    }

    @Test
    void aBusyShardUpdatesThemEverySixteenMessages() {
        Shard shard = shard(FaultHooks.NONE);
        for (int i = 0; i < 40; i++) {
            step(shard, 1, PAYEES, T0, i);
        }
        assertThat(shard.stats().messages()).isEqualTo(32);
    }

    @Test
    void failedMessagesAreCounted() {
        Shard shard = shard(new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                throw new IllegalStateException("asked for by the test");
            }
        });
        step(shard, 1, PAYEES, T0, 1);
        shard.processOne();
        assertThat(shard.stats().errors()).isEqualTo(1);
        assertThat(shard.stats().sequence()).isZero();
    }

    /** Otherwise a graph would show a restart that never happened. */
    @Test
    void totalsNeverGoDownWhenARuleSetDropsCounters() {
        Shard shard = shard(FaultHooks.NONE);
        for (long payer = 0; payer < 10_003; payer++) {
            step(shard, 1, PAYEES, T0, payer);
        }
        step(shard, 1, PAYEES, T0 - 2 * HOUR, 5); // too old for either counter
        shard.processOne();
        long drops = shard.stats().outOfWindowDrops();
        long poolMisses = shard.stats().distinctPoolMisses();
        assertThat(shard.stats().distinctSkips()).isEqualTo(3);
        assertThat(drops).isEqualTo(2);

        step(shard, 2, USERS, T0, 1);
        shard.processOne();
        assertThat(shard.stats().distinctSkips()).isEqualTo(3);
        assertThat(shard.stats().outOfWindowDrops()).isEqualTo(drops);
        assertThat(shard.stats().distinctPoolMisses()).isEqualTo(poolMisses);

        step(shard, 3, USERS_BY_DAY, T0, 1);
        shard.processOne();
        assertThat(shard.stats().outOfWindowDrops())
                .as("same keys, other windows")
                .isEqualTo(drops);

        step(shard, 4, PAYEES, T0 - 2 * HOUR, 5);
        shard.processOne();
        assertThat(shard.stats().outOfWindowDrops()).isGreaterThan(drops);
    }

    @Test
    void evictionsAreCounted() {
        Shard shard = shard(FaultHooks.NONE);
        for (int user = 0; user < 100; user++) {
            step(shard, 1, USERS, T0, user);
        }
        step(shard, 1, USERS, T0 + 27 * HOUR, 1_000);
        for (int i = 0; i < 100; i++) {
            shard.processOne();
        }
        assertThat(shard.stats().evictions()).isEqualTo(100);
        assertThat(shard.stats().keys()).isEqualTo(1);
    }

    @Test
    void aHangingShardShowsHowLongItHangs() throws InterruptedException {
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Shard shard = shard(new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                reached.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        shard.start();
        shard.offer(new ShardRequest(1, PAYEES)
                .event(T0, Checkpoint.PAYMENT, 100, 1)
                .addKey(USER, 1));
        reached.await();
        Thread.sleep(30);
        assertThat(shard.stats().silentNanos()).isGreaterThan(20_000_000);
        release.countDown();
        shard.close();
        assertThat(shard.stats().silentNanos()).as("it has ended").isZero();
    }

    @Test
    void aShardWithNothingToDoGivesSignsOfLife() throws InterruptedException {
        Shard shard = shard(FaultHooks.NONE);
        assertThat(shard.stats().silentNanos()).as("not started").isZero();
        shard.start();
        Thread.sleep(600);
        assertThat(shard.stats().silentNanos()).isLessThan(500_000_000);
        shard.close();
    }

    /** A thread can also get stuck between two messages. Then no message is being worked on, but nothing moves. */
    @Test
    void aShardThatStopsBetweenTwoMessagesIsSilent() throws InterruptedException {
        Shard shard = shard(FaultHooks.NONE);
        step(shard, 1, PAYEES, T0, 1);
        Thread.sleep(30);
        assertThat(shard.stats().silentNanos()).isGreaterThan(20_000_000);
        shard.processOne();
        assertThat(shard.stats().silentNanos()).isLessThan(20_000_000);
    }
}
