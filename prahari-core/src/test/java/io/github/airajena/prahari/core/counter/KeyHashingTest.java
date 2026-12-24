package io.github.airajena.prahari.core.counter;

import static org.assertj.core.api.Assertions.assertThat;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

class KeyHashingTest {

    /**
     * Key hashes are stored in the journal and in snapshots. If this test fails, the hash changed
     * and every existing journal would replay into the wrong keys. Never update these values to
     * make the test pass; restore the old behaviour instead.
     */
    @Test
    void hashesAreFrozenBecauseTheyArePartOfTheFileFormat() {
        assertThat(KeyHashing.user("U123")).isEqualTo(-7600317602912695457L);
        assertThat(KeyHashing.device("D77")).isEqualTo(-3263235219958489271L);
        assertThat(KeyHashing.payee("P9")).isEqualTo(5216151327291440829L);
        assertThat(KeyHashing.pair("U123", "P9")).isEqualTo(6305960333614868862L);
    }

    @Test
    void entityTypeIsPartOfTheKey() {
        assertThat(KeyHashing.user("X1")).isNotEqualTo(KeyHashing.payee("X1"));
        assertThat(KeyHashing.user("X1")).isNotEqualTo(KeyHashing.device("X1"));
    }

    @Test
    void pairSeparatorKeepsDifferentSplitsApart() {
        assertThat(KeyHashing.pair("ab", "c")).isNotEqualTo(KeyHashing.pair("a", "bc"));
    }

    @Property(tries = 500)
    void shardIsAlwaysInRange(@ForAll long keyHash, @ForAll @IntRange(min = 1, max = 64) int shards) {
        assertThat(KeyHashing.shardOf(keyHash, shards)).isBetween(0, shards - 1);
    }
}
