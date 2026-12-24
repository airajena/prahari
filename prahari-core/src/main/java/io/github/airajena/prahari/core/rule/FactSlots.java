package io.github.airajena.prahari.core.rule;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Gives every fact a rule set reads a fixed slot number in {@link Facts}, so reading a fact while
 * evaluating is one array lookup: no map, no string, no allocation (spec §9.4).
 *
 * <p>Numbers and booleans share one {@code long[]} (booleans as 0 or 1); strings have their own
 * array. Slots are assigned while a rule set is compiled; afterwards the mapping only gets read.
 */
public final class FactSlots {

    private final Map<Fact, Integer> slots = new LinkedHashMap<>();
    private int longCount;
    private int stringCount;

    /** Returns the fact's slot, assigning the next free one on first use. */
    int assign(Fact fact) {
        return slots.computeIfAbsent(fact, f -> f.type() == RuleType.STRING ? stringCount++ : longCount++);
    }

    /** The slot of a fact, or -1 if no compiled rule reads it. */
    public int slotOf(Fact fact) {
        return slots.getOrDefault(fact, -1);
    }

    /** Every fact with a slot, in assignment order. */
    public List<Fact> facts() {
        return List.copyOf(slots.keySet());
    }

    /** A fresh, zeroed facts object sized for these slots. */
    public Facts newFacts() {
        return new Facts(longCount, stringCount);
    }
}
