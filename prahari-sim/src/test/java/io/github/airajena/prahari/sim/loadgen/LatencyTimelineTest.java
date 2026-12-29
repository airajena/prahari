package io.github.airajena.prahari.sim.loadgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class LatencyTimelineTest {

    private static final long SECOND = 1_000_000_000L;

    @Test
    void leavesTheWarmUpOut() {
        LatencyTimeline times = new LatencyTimeline(Duration.ofSeconds(5), Duration.ofSeconds(2));
        times.record(0, 900);
        times.record(2 * SECOND - 1, 900);
        times.record(2 * SECOND, 100);
        times.record(5 * SECOND + 1, 200); // the last part takes what comes later
        assertThat(times.isWarmUp(2 * SECOND - 1)).isTrue();
        assertThat(times.isWarmUp(2 * SECOND)).isFalse();
        assertThat(times.measured().getTotalCount()).isEqualTo(2);
        assertThat(times.measured().getMaxValue()).isEqualTo(200);
        assertThat(times.size()).isEqualTo(5);
        assertThat(times.slot(0).getTotalCount()).isEqualTo(1);
        assertThat(times.slot(4).getTotalCount()).isEqualTo(1);
    }

    @Test
    void aLongRunHasLongerParts() {
        LatencyTimeline times = new LatencyTimeline(Duration.ofHours(1), Duration.ofSeconds(31));
        assertThat(times.size()).isEqualTo(120);
        assertThat(times.slotLength()).isEqualTo(Duration.ofSeconds(30));
        times.record(59 * SECOND, 1);
        times.record(60 * SECOND, 1);
        assertThat(times.measured().getTotalCount())
                .as("a part is warm-up or not")
                .isEqualTo(1);
    }

    @Test
    void refusesARunThatIsAllWarmUp() {
        assertThatThrownBy(() -> new LatencyTimeline(Duration.ofSeconds(5), Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
