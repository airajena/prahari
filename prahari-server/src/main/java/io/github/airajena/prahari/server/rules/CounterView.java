package io.github.airajena.prahari.server.rules;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.counter.CounterSpec;
import java.util.List;
import java.util.Locale;

/**
 * A counter in the JSON of the API.
 *
 * @param checkpoint {@code null} for a counter of outcomes, which belongs to none
 */
public record CounterView(String function, String entity, String window, Checkpoint checkpoint) {

    public static List<CounterView> of(List<CounterSpec> counters) {
        return counters.stream().map(CounterView::of).toList();
    }

    private static CounterView of(CounterSpec spec) {
        return new CounterView(
                spec.function(),
                spec.entity().name().toLowerCase(Locale.ROOT),
                spec.window().label(),
                checkpoint(spec.event()));
    }

    private static Checkpoint checkpoint(EventType event) {
        return event.isOutcome() ? null : Checkpoint.valueOf(event.name());
    }
}
