package io.github.airajena.prahari.core.counter;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Set;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

class LongSetPoolTest {

    @Property(tries = 300)
    void behavesLikeAHashSet(@ForAll @Size(max = 3_000) java.util.List<Long> values) {
        LongSetPool pool = new LongSetPool(1);
        int handle = pool.acquire();
        Set<Long> expected = new HashSet<>();
        for (long v : values) {
            assertThat(pool.add(handle, v)).isEqualTo(expected.add(v));
        }
        assertThat(pool.size(handle)).isEqualTo(expected.size());
        for (long v : expected) {
            assertThat(pool.contains(handle, v)).isTrue();
        }
    }

    @Test
    void zeroIsAValidValue() {
        LongSetPool pool = new LongSetPool(1);
        int handle = pool.acquire();
        assertThat(pool.contains(handle, 0L)).isFalse();
        assertThat(pool.add(handle, 0L)).isTrue();
        assertThat(pool.contains(handle, 0L)).isTrue();
        assertThat(pool.add(handle, 0L)).isFalse();
    }

    @Test
    void releasedArraysAreReusedWithoutNewAllocations() {
        LongSetPool pool = new LongSetPool(4);
        for (int round = 0; round < 3; round++) {
            int handle = pool.acquire();
            for (long v = 1; v <= 100; v++) {
                pool.add(handle, v);
            }
            pool.release(handle);
        }
        long missesAfterWarmUp = pool.misses();
        for (int round = 0; round < 100; round++) {
            int handle = pool.acquire();
            for (long v = 1; v <= 100; v++) {
                pool.add(handle, v);
            }
            pool.release(handle);
        }
        assertThat(pool.misses()).isEqualTo(missesAfterWarmUp);
    }

    @Test
    void releasedSetsComeBackEmpty() {
        LongSetPool pool = new LongSetPool(1);
        int first = pool.acquire();
        pool.add(first, 42L);
        pool.release(first);
        int second = pool.acquire();
        assertThat(pool.size(second)).isZero();
        assertThat(pool.contains(second, 42L)).isFalse();
    }
}
