package io.github.airajena.prahari.core.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class MessageQueueTest {

    @ParameterizedTest
    @EnumSource(QueueType.class)
    void emptyQueuePollsNull(QueueType type) {
        MessageQueue<Integer> queue = type.create(4);
        assertThat(queue.poll()).isNull();
        assertThat(queue.size()).isZero();
        assertThat(queue.capacity()).isEqualTo(4);
    }

    @ParameterizedTest
    @EnumSource(QueueType.class)
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void fullQueueRejectsOfferImmediately(QueueType type) {
        MessageQueue<Integer> queue = type.create(4);
        for (int i = 0; i < 4; i++) {
            assertThat(queue.offer(i)).isTrue();
        }
        assertThat(queue.size()).isEqualTo(4);

        long start = System.nanoTime();
        boolean accepted = queue.offer(99);
        long tookNanos = System.nanoTime() - start;

        assertThat(accepted).as("offer on a full queue").isFalse();
        assertThat(tookNanos).as("offer must not wait for space").isLessThan(TimeUnit.MILLISECONDS.toNanos(50));

        assertThat(queue.poll()).isZero();
        assertThat(queue.offer(4)).as("room again after one poll").isTrue();
    }

    @ParameterizedTest
    @EnumSource(QueueType.class)
    void keepsFifoOrderAcrossManyWrapArounds(QueueType type) {
        MessageQueue<Integer> queue = type.create(8);
        int next = 0;
        int expected = 0;
        for (int round = 0; round < 10_000; round++) {
            int batch = 1 + round % 8;
            for (int i = 0; i < batch; i++) {
                assertThat(queue.offer(next++)).isTrue();
            }
            for (int i = 0; i < batch; i++) {
                assertThat(queue.poll()).isEqualTo(expected++);
            }
        }
        assertThat(queue.poll()).isNull();
    }

    @ParameterizedTest
    @EnumSource(QueueType.class)
    void capacityMustBeAPowerOfTwo(QueueType type) {
        assertThatThrownBy(() -> type.create(3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> type.create(1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ringBufferRejectsNull() {
        MpscRingBuffer<Object> ring = new MpscRingBuffer<>(4);
        assertThatThrownBy(() -> ring.offer(null)).isInstanceOf(NullPointerException.class);
    }
}
