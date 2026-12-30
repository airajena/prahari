package io.github.airajena.prahari.core.shard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class HotKeysTest {

    private final HotKeys hot = new HotKeys();
    private final ShardRequest message = new ShardRequest(1, new CounterLayout(List.of()));

    private void payment(String user, String payee) {
        message.event(1, Checkpoint.PAYMENT, 1, 1)
                .addKey(EntityType.USER, KeyHashing.user(user), user)
                .addKey(EntityType.PAYEE, KeyHashing.payee(payee), payee)
                .addKey(EntityType.PAIR, KeyHashing.pair(user, payee));
        hot.sample(message);
    }

    @Test
    void findsTheHeavyKeysAmongManyOthers() {
        Random random = new Random(1);
        hot.tick(0);
        for (int i = 0; i < 20_000; i++) {
            int which = random.nextInt(100);
            // Everybody else appears once, so each of them throws another key out.
            payment("U" + i, which < 30 ? "GIANT" : which < 40 ? "BIG" : "P" + i);
        }
        assertThat(hot.latest()).as("not before the time is up").isEmpty();
        hot.tick(HotKeys.INTERVAL_NANOS);

        assertThat(hot.latest()).extracting(HotKey::name).startsWith("GIANT", "BIG");
        HotKey giant = hot.latest().getFirst();
        assertThat(giant.entity()).isEqualTo(EntityType.PAYEE);
        assertThat(giant.share()).isCloseTo(0.30, within(0.02));
        assertThat(hot.latest().get(1).share()).isBetween(0.07, 0.11);
    }

    @Test
    void neverClaimsMoreThanAKeyReallyHad() {
        hot.tick(0);
        for (int i = 0; i < 1_000; i++) {
            payment("U" + i, "P" + i);
        }
        for (int i = 0; i < 100; i++) {
            payment("U" + i, "LATE"); // takes over the count of another key
        }
        hot.tick(HotKeys.INTERVAL_NANOS);
        assertThat(hot.latest()).extracting(HotKey::name).containsExactly("LATE");
        assertThat(hot.latest().getFirst().share()).isLessThanOrEqualTo(100 / 1_100.0);
    }

    @Test
    void forgetsAKeyThatIsNotHotAnyMore() {
        hot.tick(0);
        for (int i = 0; i < 100; i++) {
            payment("U" + i, "GIANT");
        }
        hot.tick(HotKeys.INTERVAL_NANOS);
        assertThat(hot.latest()).hasSize(1);
        hot.tick(2 * HotKeys.INTERVAL_NANOS);
        assertThat(hot.latest()).isEmpty();
    }

    /** With counts left over, two hot keys could only throw each other out, and neither would be seen. */
    @Test
    void everyIntervalStartsFromZero() {
        hot.tick(0);
        for (int i = 0; i < HotKeys.TRACKED; i++) {
            for (int n = 0; n < (i == 5 ? 1 : 100); n++) {
                paymentTo("OLD" + i);
            }
        }
        hot.tick(HotKeys.INTERVAL_NANOS);
        for (int i = 0; i < HotKeys.TRACKED; i++) {
            paymentTo("P" + i);
        }
        for (int i = 0; i < 50; i++) {
            paymentTo("HOT1");
            paymentTo("HOT2");
        }
        hot.tick(2 * HotKeys.INTERVAL_NANOS);
        assertThat(hot.latest()).extracting(HotKey::name).containsExactlyInAnyOrder("HOT1", "HOT2");
    }

    private void paymentTo(String payee) {
        message.event(1, Checkpoint.PAYMENT, 1, 1).addKey(EntityType.PAYEE, KeyHashing.payee(payee), payee);
        hot.sample(message);
    }

    @Test
    void aShardFindsItsHotKeysWhileItWorks() {
        Shard shard = new Shard(
                0, new CounterLayout(List.of()), new io.github.airajena.prahari.core.queue.MpscRingBuffer<>(16));
        for (int i = 0; i < 800; i++) {
            message.event(1, Checkpoint.PAYMENT, 1, 1).addKey(EntityType.PAYEE, 7, i % 4 == 3 ? "OTHER" : "GIANT");
            shard.offer(message);
            shard.processOne();
        }
        shard.stats().hotKeys().tick(System.nanoTime() + HotKeys.INTERVAL_NANOS);
        assertThat(shard.stats().hottestKeys()).hasSize(1);
        assertThat(shard.stats().hottestKeys().getFirst().share()).isEqualTo(1);
    }
}
