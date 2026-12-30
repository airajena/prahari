package io.github.airajena.prahari.server.outcomes;

import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.decision.PaymentOutcome;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/** Counts what the outcome feed brings. */
@Component
class OutcomeMetrics {

    private final Map<EventType, Counter> outcomes = new EnumMap<>(EventType.class);
    private final Counter tooOld;
    private final Counter unusable;
    private final Timer age;
    private final AtomicLong lag = new AtomicLong();

    OutcomeMetrics(MeterRegistry metrics) {
        for (EventType type : EventType.values()) {
            if (type.isOutcome()) {
                outcomes.put(type, metrics.counter("prahari.outcome.events", "type", type.name()));
            }
        }
        tooOld = metrics.counter("prahari.outcomes.too.old");
        unusable = metrics.counter("prahari.outcomes.dlq");
        age = Timer.builder("prahari.outcome.event.age")
                .serviceLevelObjectives(
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(10),
                        Duration.ofMinutes(1),
                        Duration.ofMinutes(10),
                        Duration.ofHours(1),
                        Duration.ofHours(6),
                        Duration.ofHours(24),
                        Duration.ofDays(7))
                .register(metrics);
        Gauge.builder("prahari.outcome.consumer.lag.records", lag::get).register(metrics);
    }

    void counted(PaymentOutcome outcome, long nowMicros, boolean isTooOld) {
        outcomes.get(outcome.type()).increment();
        age.record(Math.max(0, nowMicros - outcome.eventMicros()), TimeUnit.MICROSECONDS);
        if (isTooOld) {
            tooOld.increment();
        }
    }

    void unusable() {
        unusable.increment();
    }

    void lag(long records) {
        lag.set(records);
    }
}
