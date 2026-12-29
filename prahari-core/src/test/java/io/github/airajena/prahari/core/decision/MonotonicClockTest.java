package io.github.airajena.prahari.core.decision;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** FM-CLK-1 to FM-CLK-3. */
class MonotonicClockTest {

    private static final long T0 = 1_766_000_000_000_000L;
    private static final long HOUR = 3_600_000_000L;

    private long wall = T0;
    private long nanos = 5_000;

    private MonotonicClock clock(long newestJournaled) {
        return new MonotonicClock(newestJournaled, () -> wall, () -> nanos);
    }

    private void pass(long seconds) {
        nanos += TimeUnit.SECONDS.toNanos(seconds);
        wall += TimeUnit.SECONDS.toMicros(seconds);
    }

    @Test
    void followsElapsedTime() {
        MonotonicClock clock = clock(0);
        assertThat(clock.nowMicros()).isEqualTo(T0);
        pass(3);
        assertThat(clock.nowMicros()).isEqualTo(T0 + 3_000_000);
    }

    @Test
    void ignoresAWallClockThatJumpsBack() {
        MonotonicClock clock = clock(0);
        wall -= HOUR;
        long last = clock.nowMicros();
        for (int i = 0; i < 100; i++) {
            pass(5);
            long now = clock.nowMicros();
            assertThat(now).isEqualTo(last + 5_000_000);
            last = now;
        }
        assertThat(clock.nowMicros() - wall).isEqualTo(HOUR);
    }

    @Test
    void catchesUpSlowlyWhenTheWallClockJumpsAhead() {
        MonotonicClock clock = clock(0);
        wall += HOUR;
        pass(10);
        assertThat(clock.nowMicros()).isEqualTo(T0 + 10_000_000 + 100_000);
        pass(9);
        assertThat(clock.nowMicros()).as("not due yet").isEqualTo(T0 + 19_000_000 + 100_000);
        pass(1);
        assertThat(clock.nowMicros()).isEqualTo(T0 + 20_000_000 + 200_000);
    }

    @Test
    void startsAfterTheNewestJournaledEvent() {
        assertThat(clock(T0 + HOUR).nowMicros()).isEqualTo(T0 + HOUR + 1);
    }

    @Test
    void sequenceStartsAfterTheJournalAndTheClock() {
        assertThat(new Sequencer(() -> 500, 0).next()).isEqualTo(500);
        Sequencer afterJournal = new Sequencer(() -> 500, 900);
        assertThat(afterJournal.next()).isEqualTo(901);
        assertThat(afterJournal.next()).isEqualTo(902);
    }
}
