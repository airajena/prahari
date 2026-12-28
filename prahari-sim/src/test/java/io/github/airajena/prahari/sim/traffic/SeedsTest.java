package io.github.airajena.prahari.sim.traffic;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SeedsTest {

    @Test
    void everyNameAndEverySeedHasItsOwnStream() {
        Set<Long> firstNumbers = new HashSet<>();
        for (long seed = 0; seed < 100; seed++) {
            for (Scenario scenario : Scenario.values()) {
                firstNumbers.add(Seeds.stream(seed, scenario.name()).nextLong());
            }
        }
        assertThat(firstNumbers).hasSize(100 * Scenario.values().length);
        assertThat(Seeds.stream(1, "a").nextLong())
                .isEqualTo(Seeds.stream(1, "a").nextLong());
    }

    @Test
    void idsNeverRepeatAndAnAccountDoesNotShareDigitsWithADevice() {
        Set<String> digits = new HashSet<>();
        for (int i = 0; i < 100_000; i++) {
            digits.add(Seeds.id('a', 42, i).substring(1));
            digits.add(Seeds.id('d', 42, i).substring(1));
        }
        assertThat(digits).hasSize(200_000);
    }
}
