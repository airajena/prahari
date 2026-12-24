package io.github.airajena.prahari.core.counter;

import io.github.airajena.prahari.core.Checkpoint;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A deliberately simple, slow model of {@link CounterTable}, used only by tests.
 *
 * <p>It keeps every event in a list and recomputes each counter from scratch on every read. It
 * follows the same bucket rule as the real table (buckets aligned to the epoch, reads "as of" the
 * newest bucket seen, events older than the whole window dropped), so the two must agree exactly.
 * It has no distinct cap and no eviction.
 */
final class ReferenceCounters {

    private record Event(long bucketTime, Checkpoint checkpoint, long amount, long value, Set<Window> acceptedIn) {}

    private final List<CounterSpec> specs;
    private final Map<Long, List<Event>> eventsByKey = new HashMap<>();
    private final Map<Long, EnumMap<Window, Long>> headsByKey = new HashMap<>();

    ReferenceCounters(List<CounterSpec> specs) {
        this.specs = List.copyOf(specs);
    }

    long[] readAndAdd(long key, long eventMicros, Checkpoint checkpoint, long amount, long value) {
        EnumMap<Window, Long> heads = headsByKey.computeIfAbsent(key, k -> new EnumMap<>(Window.class));
        Set<Window> acceptedIn = new HashSet<>();
        for (Window w : Window.values()) {
            long bucket = w.bucketOf(eventMicros);
            long head = Math.max(heads.getOrDefault(w, bucket), bucket);
            heads.put(w, head);
            if (bucket > head - Window.BUCKETS) {
                acceptedIn.add(w);
            }
        }

        List<Event> events = eventsByKey.computeIfAbsent(key, k -> new ArrayList<>());
        long[] values = new long[specs.size()];
        for (int i = 0; i < specs.size(); i++) {
            CounterSpec spec = specs.get(i);
            long head = heads.get(spec.window());
            long count = 0;
            long sum = 0;
            Set<Long> distinct = new HashSet<>();
            for (Event e : events) {
                long bucket = spec.window().bucketOf(e.bucketTime());
                boolean inWindow = bucket > head - Window.BUCKETS && bucket <= head;
                if (e.checkpoint() == spec.checkpoint() && e.acceptedIn().contains(spec.window()) && inWindow) {
                    count++;
                    sum += e.amount();
                    distinct.add(e.value());
                }
            }
            values[i] = switch (spec.kind()) {
                case COUNT -> count;
                case SUM -> sum;
                case DISTINCT -> distinct.size();
            };
        }
        events.add(new Event(eventMicros, checkpoint, amount, value, acceptedIn));
        return values;
    }
}
