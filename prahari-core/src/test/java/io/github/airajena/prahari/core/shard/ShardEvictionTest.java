package io.github.airajena.prahari.core.shard;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.queue.QueueType;
import org.junit.jupiter.api.Test;

/** FR-20: keys idle for 26 hours of event time are dropped, so memory stops growing. */
class ShardEvictionTest {

    private static final long T0 = 1_766_000_000_000_000L;
    private static final long SECOND = 1_000_000L;
    private static final long HOUR = 3_600 * SECOND;

    private final Shard shard =
            new Shard(0, Layouts.userOnly(), QueueType.JCTOOLS.create(4), Shard.defaultIdleStrategy());
    private final ShardRequest request = new ShardRequest(2);

    private void send(long keyHash, long micros) {
        shard.offer(request.event(micros, Checkpoint.PAYMENT, 1, 0).addKey(EntityType.USER, keyHash));
        shard.processOne();
    }

    @Test
    void brandNewKeyEverySecondUnderFullLoadStaysBounded() {
        // Worst case: the shard is never idle and every event brings a new key, for 100 hours.
        // Without eviction that is 360,000 keys. With it, keys stop at a plateau: those active in
        // the last 26 h, plus the keys waiting for the sweep cursor to come round.
        int peakAfterWarmUp = 0;
        int atSeventyHours = 0;
        long events = 100 * 3_600;
        for (long i = 0; i < events; i++) {
            send(i, T0 + i * SECOND);
            if (i == 70 * 3_600) {
                atSeventyHours = shard.keyCount();
            }
            if (i > 70 * 3_600) {
                peakAfterWarmUp = Math.max(peakAfterWarmUp, shard.keyCount());
            }
        }
        int live26h = 26 * 3_600;
        assertThat(shard.keyCount()).isGreaterThanOrEqualTo(live26h);
        assertThat(peakAfterWarmUp)
                .as("keys between 70 h and 100 h must not keep growing")
                .isLessThanOrEqualTo(atSeventyHours + live26h / 10);
        assertThat(peakAfterWarmUp).as("plateau near 4/3 of the live keys").isLessThan(live26h * 3 / 2);
    }

    @Test
    void idleSweepRemovesStaleKeysWhenTheQueueIsEmpty() {
        for (int k = 0; k < 1_000; k++) {
            send(k, T0);
        }
        send(1_000_000, T0 + 27 * HOUR); // event time moves past the 26 h threshold for the first 1,000

        for (int i = 0; i < 100; i++) {
            assertThat(shard.processOne()).isFalse(); // empty queue: each step sweeps 64 slots
        }
        assertThat(shard.keyCount()).isEqualTo(1);
    }

    @Test
    void keysActiveWithinTheWindowAreNeverEvicted() {
        for (int k = 0; k < 100; k++) {
            send(k, T0);
        }
        send(500, T0 + 25 * HOUR);
        for (int i = 0; i < 100; i++) {
            shard.processOne();
        }
        assertThat(shard.keyCount()).isEqualTo(101);
    }
}
