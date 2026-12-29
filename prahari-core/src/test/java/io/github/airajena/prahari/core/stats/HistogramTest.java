package io.github.airajena.prahari.core.stats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class HistogramTest {

    @Test
    void aValueOnTheEdgeBelongsToTheLowerBucket() {
        Histogram histogram = new Histogram(10, 20);
        for (long value : new long[] {0, 10, 11, 20, 21, 1_000}) {
            histogram.record(value);
        }
        assertThat(histogram.counts()).containsExactly(2, 2, 2);
        assertThat(histogram.sum()).isEqualTo(1_062);
    }

    @Test
    void microsecondsBecomeNanoseconds() {
        assertThat(Histogram.ofMicros(1, 50).upperBounds()).containsExactly(1_000, 50_000);
    }

    @Test
    void boundsMustRise() {
        assertThatThrownBy(() -> new Histogram(10, 10)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nothingIsLostWhenManyThreadsRecord() throws InterruptedException {
        Histogram histogram = new Histogram(1);
        Thread[] threads = new Thread[4];
        for (int t = 0; t < threads.length; t++) {
            threads[t] = Thread.ofPlatform().start(() -> {
                for (int i = 0; i < 100_000; i++) {
                    histogram.record(1 + (i & 1));
                }
            });
        }
        for (Thread thread : threads) {
            thread.join();
        }
        assertThat(histogram.counts()).containsExactly(200_000, 200_000);
        assertThat(histogram.sum()).isEqualTo(600_000);
    }
}
