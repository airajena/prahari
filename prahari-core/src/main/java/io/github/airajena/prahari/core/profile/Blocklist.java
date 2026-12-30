package io.github.airajena.prahari.core.profile;

import io.github.airajena.prahari.core.counter.EntityType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Devices and payees that took part in confirmed fraud (FR-54), and since when.
 *
 * <p>This is a copy of what Postgres has, like the profiles. It is not in the shards, because a decision writes
 * down what it read here, and that is all a replay needs. It remembers entries that were removed, so that a
 * back-test sees the list as it was.
 */
public final class Blocklist {

    /**
     * From when until when somebody was on the list.
     *
     * @param untilMicros {@link Long#MAX_VALUE} for as long as nobody removes it
     */
    public record Entry(EntityType entity, String id, long fromMicros, long untilMicros) {

        public static final long STILL_ON = Long.MAX_VALUE;

        public Entry {
            if (entity != EntityType.DEVICE && entity != EntityType.PAYEE) {
                throw new IllegalArgumentException("only devices and payees can be on the blocklist, not a " + entity);
            }
            if (id.isEmpty()) {
                throw new IllegalArgumentException("a blocklist entry needs an ID");
            }
        }
    }

    private final Map<String, List<Entry>> devices = new ConcurrentHashMap<>();
    private final Map<String, List<Entry>> payees = new ConcurrentHashMap<>();

    private Map<String, List<Entry>> of(EntityType entity) {
        return entity == EntityType.DEVICE ? devices : payees;
    }

    /** Puts an entry of Postgres here. One that is here already gets the new end. */
    public void put(Entry entry) {
        of(entry.entity()).compute(entry.id(), (_, old) -> {
            List<Entry> entries = new ArrayList<>(old == null ? List.of() : old);
            entries.removeIf(e -> e.fromMicros() == entry.fromMicros());
            entries.add(entry);
            return List.copyOf(entries);
        });
    }

    /** Whether it was on the list at this moment. For a request with an empty ID always {@code false}. */
    public boolean contains(EntityType entity, String id, long micros) {
        List<Entry> entries = of(entity).get(id);
        if (entries == null) {
            return false;
        }
        for (Entry entry : entries) {
            if (entry.fromMicros() <= micros && micros < entry.untilMicros()) {
                return true;
            }
        }
        return false;
    }

    /** How many are on the list now. Goes through all of them. */
    public long size(EntityType entity) {
        return of(entity).values().stream()
                .filter(entries -> entries.stream().anyMatch(e -> e.untilMicros() == Entry.STILL_ON))
                .count();
    }
}
