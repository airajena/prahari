package io.github.airajena.prahari.core.rule;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.CounterSpec;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Numbers every counter, profile and blocklist field of a rule set, so the journal can store a fact as a small
 * number instead of a name (06 §3.5). The order depends only on the rules: counters first, then
 * the fields. Compiling the same rules again gives the same numbers.
 *
 * <p>Request fields are left out, because the journal stores the whole request anyway.
 */
public final class FeatureTable {

    /** One numbered feature and where its value sits in {@link Facts}. */
    public sealed interface Entry {
        int id();

        int slot();

        /** @param saturatedSlot for a distinct counter, where its saturated flag sits; otherwise -1 */
        record Counter(int id, CounterSpec spec, int slot, int saturatedSlot) implements Entry {}

        record Stored(int id, FeatureField field, int slot) implements Entry {}
    }

    private final List<String> names;
    private final Map<Checkpoint, List<Entry>> read = new EnumMap<>(Checkpoint.class);

    FeatureTable(List<CounterSpec> counters, Map<Checkpoint, CheckpointPlan> plans, FactSlots slots) {
        List<FeatureField> fields = plans.values().stream()
                .flatMap(p -> p.storedFields().stream())
                .distinct()
                .sorted()
                .toList();
        List<String> all = new ArrayList<>();
        counters.forEach(c -> all.add(c.toString()));
        fields.forEach(f -> all.add(f.fieldName()));
        this.names = List.copyOf(all);

        plans.forEach((checkpoint, plan) -> {
            List<Entry> entries = new ArrayList<>();
            for (CounterSpec spec : plan.read()) {
                entries.add(new Entry.Counter(
                        counters.indexOf(spec),
                        spec,
                        slots.slotOf(new Fact.Counter(spec)),
                        slots.slotOf(new Fact.Saturated(spec))));
            }
            for (FeatureField field : plan.storedFields()) {
                entries.add(new Entry.Stored(
                        counters.size() + fields.indexOf(field), field, slots.slotOf(new Fact.Field(field))));
            }
            read.put(checkpoint, List.copyOf(entries));
        });
    }

    /** Feature names, by number. */
    public List<String> names() {
        return names;
    }

    /** The features that rules at this checkpoint read. */
    public List<Entry> readAt(Checkpoint checkpoint) {
        return read.get(checkpoint);
    }
}
