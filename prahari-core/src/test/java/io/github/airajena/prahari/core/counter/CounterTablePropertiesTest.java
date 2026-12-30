package io.github.airajena.prahari.core.counter;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.EventType;
import java.util.ArrayList;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

/**
 * Property tests: thousands of random event sequences, comparing the real table with the simple
 * reference model after every single event (FR-14 to FR-17, FR-20).
 */
class CounterTablePropertiesTest {

    private static final long T0 = 1_766_000_000_000_000L; // a fixed instant in December 2025
    private static final long MAX_JITTER_MICROS = 30L * 60_000_000L;
    private static final long MAX_LATE_MICROS = 30L * 3_600_000_000L; // too late for every window (TS-17c)

    /** One generated step: how far time moves, how late the event is stamped, and the event. */
    record Step(
            long advanceMicros, long lateByMicros, int key, EventType type, long amount, int payer, boolean sweep) {}

    @Property(tries = 1_000)
    void realTableMatchesReferenceAfterEveryEvent(@ForAll("steps") List<Step> steps) {
        List<CounterSpec> specs = allPayeeSpecs();
        CounterTable table = new CounterTable(EntityType.PAYEE, specs, 2);
        ReferenceCounters reference = new ReferenceCounters(specs);
        long[] out = new long[specs.size()];

        long now = T0;
        long newest = Long.MIN_VALUE;
        for (Step step : steps) {
            now += step.advanceMicros();
            // Only outcomes are very late. A request gets its time from the engine itself.
            boolean outcome = step.type().isOutcome();
            long eventMicros = now - (outcome ? step.lateByMicros() : Math.min(step.lateByMicros(), MAX_JITTER_MICROS));
            newest = Math.max(newest, eventMicros);
            long key = KeyHashing.payee("P" + step.key());
            long payer = KeyHashing.user("U" + step.payer());

            if (outcome) { // nobody reads counters as they were at some earlier time
                table.add(key, eventMicros, step.type(), step.amount(), payer);
                reference.readAndAdd(key, eventMicros, step.type(), step.amount(), payer);
                continue;
            }
            long mask = table.readAndAdd(key, eventMicros, step.type(), step.amount(), payer, out);
            long[] expected = reference.readAndAdd(key, eventMicros, step.type(), step.amount(), payer);

            assertThat(mask).as("never saturated below the cap").isZero();
            assertThat(out).as("counters after %s", step).containsExactly(expected);

            if (step.sweep()) {
                // Eviction only removes keys whose counters are all zero, so it must never change
                // what later reads return.
                table.sweep(8, newest);
            }
        }
    }

    @Property(tries = 300)
    void bucketedCountStaysWithinOneBucketOfAnExactWindow(@ForAll("inOrderTimes") List<Long> gaps) {
        CounterSpec spec = new CounterSpec(EntityType.USER, CounterKind.COUNT, Window.ONE_MINUTE, EventType.PAYMENT);
        CounterTable table = new CounterTable(EntityType.USER, List.of(spec), 1);
        long[] out = new long[1];
        List<Long> seen = new ArrayList<>();
        long now = T0;
        for (long gap : gaps) {
            now += gap;
            table.readAndAdd(1L, now, EventType.PAYMENT, 0, 0, out);
            long window = Window.ONE_MINUTE.lengthMicros();
            long bucket = Window.ONE_MINUTE.bucketMicros();
            long t = now;
            long exactFullWindow = seen.stream().filter(s -> s > t - window).count();
            long exactWindowMinusBucket =
                    seen.stream().filter(s -> s > t - window + bucket).count();
            assertThat(out[0]).isBetween(exactWindowMinusBucket, exactFullWindow);
            seen.add(now);
        }
    }

    @Provide
    Arbitrary<List<Step>> steps() {
        Arbitrary<Long> advance = Arbitraries.frequencyOf(
                net.jqwik.api.Tuple.of(70, Arbitraries.longs().between(0, 30_000_000L)),
                net.jqwik.api.Tuple.of(20, Arbitraries.longs().between(0, 30L * 60_000_000L)),
                net.jqwik.api.Tuple.of(10, Arbitraries.longs().between(0, 30L * 3_600_000_000L)));
        Arbitrary<Long> late = Arbitraries.frequencyOf(
                net.jqwik.api.Tuple.of(70, Arbitraries.just(0L)),
                net.jqwik.api.Tuple.of(20, Arbitraries.longs().between(0, MAX_JITTER_MICROS)),
                net.jqwik.api.Tuple.of(10, Arbitraries.longs().between(0, MAX_LATE_MICROS)));
        Arbitrary<Step> step = Combinators.combine(
                        advance,
                        late,
                        Arbitraries.integers().between(0, 4),
                        Arbitraries.of(EventType.class),
                        Arbitraries.longs().between(1, 10_000_000L),
                        Arbitraries.integers().between(0, 19),
                        Arbitraries.integers().between(0, 9).map(n -> n == 0))
                .as(Step::new);
        return step.list().ofMinSize(1).ofMaxSize(300);
    }

    @Provide
    Arbitrary<List<Long>> inOrderTimes() {
        return Arbitraries.longs().between(0, 20_000_000L).list().ofMinSize(1).ofMaxSize(200);
    }

    static List<CounterSpec> allPayeeSpecs() {
        List<CounterSpec> specs = new ArrayList<>();
        for (CounterKind kind : CounterKind.values()) {
            for (Window window : Window.values()) {
                for (EventType type : EventType.values()) {
                    if (!type.isOutcome() || kind != CounterKind.DISTINCT) {
                        specs.add(new CounterSpec(EntityType.PAYEE, kind, window, type));
                    }
                }
            }
        }
        return specs;
    }
}
