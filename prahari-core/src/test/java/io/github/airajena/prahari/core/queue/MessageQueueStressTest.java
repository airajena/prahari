package io.github.airajena.prahari.core.queue;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Many producers, one consumer, millions of messages, small queue so producers keep hitting "full".
 *
 * <p>Each message encodes (producer, sequence). The consumer expects every producer's sequence
 * numbers to arrive as exactly 0, 1, 2, ... That one check proves three things at once: nothing is
 * lost (a gap would fail), nothing is duplicated (a repeat would fail) and each producer's order is
 * kept (a swap would fail).
 *
 * <p>Capacity must be a power of two (index maths uses {@code & mask}), so a size like 3 is
 * rejected at construction instead of stress-tested; see {@code MessageQueueTest}.
 *
 * <p>CI runs 8 × 1 million. The M2 acceptance run uses {@code
 * -Dprahari.stress.messagesPerProducer=10000000}.
 */
class MessageQueueStressTest {

    private static final int SEQ_BITS = 40;
    private static final long SEQ_MASK = (1L << SEQ_BITS) - 1;

    @ParameterizedTest
    @EnumSource(QueueType.class)
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    void everyMessageArrivesExactlyOnceInProducerOrder(QueueType type) throws Exception {
        long perProducer = Long.getLong("prahari.stress.messagesPerProducer", 1_000_000L);
        long millis = stress(type, 8, 1024, perProducer);
        System.out.printf(
                "%s: 8 producers x %,d messages in %,d ms (%,.1f M msg/s)%n",
                type, perProducer, millis, 8 * perProducer / 1_000.0 / Math.max(1, millis));
    }

    /** TS-09 shapes: tiny capacities that fill and wrap constantly, and more producers than cores. */
    static Stream<Arguments> shapes() {
        return Stream.of(QueueType.values())
                .flatMap(type -> Stream.of(
                        Arguments.of(type, 1, 2),
                        Arguments.of(type, 2, 4),
                        Arguments.of(type, 4, 2),
                        Arguments.of(type, 16, 4),
                        Arguments.of(type, 64, 1024)));
    }

    @ParameterizedTest(name = "{0}: {1} producers, capacity {2}")
    @MethodSource("shapes")
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    void holdsForEveryProducerCountAndCapacity(QueueType type, int producers, int capacity) throws Exception {
        stress(type, producers, capacity, 20_000);
    }

    /** Runs one stress round and fails on the first lost, duplicated or reordered message. Returns milliseconds. */
    private static long stress(QueueType type, int producerCount, int capacity, long perProducer) throws Exception {
        MessageQueue<Long> queue = type.create(capacity);
        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<Throwable> producerError = new AtomicReference<>();

        List<Thread> producers = new ArrayList<>();
        for (int p = 0; p < producerCount; p++) {
            long tag = (long) p << SEQ_BITS;
            producers.add(Thread.ofPlatform().name("producer-" + p).start(() -> {
                try {
                    go.await();
                    for (long seq = 0; seq < perProducer; seq++) {
                        Long message = tag | seq;
                        while (!queue.offer(message)) {
                            Thread.onSpinWait();
                        }
                    }
                } catch (Throwable t) {
                    producerError.set(t);
                }
            }));
        }

        long[] expectedNext = new long[producerCount];
        long total = perProducer * producerCount;
        long start = System.nanoTime();
        go.countDown();
        for (long received = 0; received < total; ) {
            Long message = queue.poll();
            if (message == null) {
                Thread.onSpinWait();
                continue;
            }
            int producer = (int) (message >>> SEQ_BITS);
            long seq = message & SEQ_MASK;
            if (seq != expectedNext[producer]) {
                throw new AssertionError("producer " + producer + ": expected seq " + expectedNext[producer]
                        + " but got " + seq + " (" + type + ")");
            }
            expectedNext[producer]++;
            received++;
        }
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        for (Thread t : producers) {
            t.join();
        }

        assertThat(producerError.get()).isNull();
        assertThat(expectedNext).containsOnly(perProducer);
        assertThat(queue.poll()).as("nothing extra left over").isNull();
        return millis;
    }
}
