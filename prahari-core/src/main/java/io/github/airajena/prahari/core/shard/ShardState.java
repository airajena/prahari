package io.github.airajena.prahari.core.shard;

import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.CounterTable;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import java.util.List;

/**
 * Everything one shard owns: its counter tables, its {@code shardSeq} and its eviction cursor.
 *
 * <p>Not thread-safe. {@link Shard} gives it to a single owner thread; {@link LockingCounterStore}
 * guards it with a lock instead.
 */
final class ShardState {

    /** Slots each table checks per sweep step (06 §4.6). */
    static final int SWEEP_SLOTS = 64;

    /**
     * When busy, sweep once every 16 messages: 4 slots checked per message per table. A message adds
     * at most 1 new key per table, so the sweep cursor laps the table at least 4 times faster than
     * keys arrive. Even at 100% load with a new key every message, keys plateau at about 4/3 of the
     * keys active in the last 26 hours (FR-20).
     */
    static final int BUSY_SWEEP_EVERY = 16;

    private final CounterTable[] tables = new CounterTable[EntityType.values().length];
    private final int initialKeysPerTable;
    private CounterLayout layout;
    private long layoutVersion = -1;
    private boolean updating;
    private long shardSeq;
    private long newestEventMicros = Long.MIN_VALUE;
    private int sinceSweep;
    private long evictions;

    // What tables that are gone had counted, so that these numbers never go down.
    private long pastDistinctSkips;
    private long pastOutOfWindowDrops;
    private long pastPoolMisses;

    ShardState(CounterLayout layout, int initialKeysPerTable) {
        for (EntityType entity : EntityType.values()) {
            List<CounterSpec> specs = layout.specsFor(entity);
            if (!specs.isEmpty()) {
                tables[entity.ordinal()] = new CounterTable(entity, specs, initialKeysPerTable);
            }
        }
        this.layout = layout;
        this.initialKeysPerTable = initialKeysPerTable;
    }

    /**
     * Applies one event: reads and adds every key, in order. Returns the event's {@code shardSeq}.
     *
     * <p>If the request carries a newer layout version, the shard first switches to that layout, so
     * the switch sits at an exact point in the shard's event order and replay can repeat it (06 §4.4).
     */
    long apply(ShardRequest request) {
        updating = true;
        switchTo(request.layout(), request.layoutVersion());
        boolean sameLayout = request.layout() == layout || request.layout().equals(layout);
        long seq = ++shardSeq;
        long micros = request.eventMicros();
        if (micros > newestEventMicros) {
            newestEventMicros = micros;
        }
        for (int k = 0; k < request.keyCount(); k++) {
            EntityType entity = request.entity(k);
            CounterTable table = tables[entity.ordinal()];
            if (table == null) {
                request.clearValues(k);
                continue;
            }
            if (!request.wantsValues()) {
                table.add(request.keyHash(k), micros, request.checkpoint(), request.amountPaise(), request.payerHash());
                continue;
            }
            long[] out =
                    sameLayout ? request.valuesOut(k) : new long[table.specs().size()];
            long mask = table.readAndAdd(
                    request.keyHash(k), micros, request.checkpoint(), request.amountPaise(), request.payerHash(), out);
            if (sameLayout) {
                request.saturatedMask(k, mask);
            } else {
                copyByName(table.specs(), out, mask, request, k);
            }
        }
        updating = false;
        return seq;
    }

    /**
     * {@code true} if {@link #apply} threw half-way, so the counters can no longer be trusted
     * (FM-SHD-5). The shard must then stop.
     */
    boolean isBroken() {
        return updating;
    }

    /** Changes the counters kept, if {@code version} is newer. */
    void switchTo(CounterLayout next, long version) {
        if (version <= layoutVersion) {
            return;
        }
        if (!next.equals(layout)) {
            for (EntityType entity : EntityType.values()) {
                List<CounterSpec> specs = next.specsFor(entity);
                CounterTable table = tables[entity.ordinal()];
                if (specs.isEmpty()) {
                    if (table != null) {
                        pastDistinctSkips += table.distinctSkips();
                        pastOutOfWindowDrops += table.outOfWindowDrops();
                        pastPoolMisses += table.distinctPoolMisses();
                    }
                    tables[entity.ordinal()] = null;
                } else if (table == null) {
                    tables[entity.ordinal()] = new CounterTable(entity, specs, initialKeysPerTable);
                } else if (!table.specs().equals(specs)) {
                    tables[entity.ordinal()] = table.withSpecs(specs);
                }
            }
        }
        layout = next;
        layoutVersion = version;
    }

    /**
     * Answers a request that started under an older rule set, just after a switch. Its counters are
     * looked up by name; one that is no longer kept reads as 0. Only the few requests in flight
     * during a publish come here, so allocating is fine.
     */
    private static void copyByName(List<CounterSpec> kept, long[] values, long mask, ShardRequest request, int key) {
        request.clearValues(key);
        List<CounterSpec> wanted = request.layout().specsFor(request.entity(key));
        long wantedMask = 0;
        for (int i = 0; i < wanted.size(); i++) {
            int at = kept.indexOf(wanted.get(i));
            if (at >= 0) {
                request.valuesOut(key)[i] = values[at];
                wantedMask |= ((mask >>> at) & 1L) << i;
            }
        }
        request.saturatedMask(key, wantedMask);
    }

    /**
     * Called after each message: runs a sweep step every {@link #BUSY_SWEEP_EVERY} messages.
     *
     * @return whether it did
     */
    boolean afterMessage() {
        if (++sinceSweep >= BUSY_SWEEP_EVERY) {
            sweepStep();
            return true;
        }
        return false;
    }

    /** Checks the next {@link #SWEEP_SLOTS} slots of every table for idle keys. */
    int sweepStep() {
        sinceSweep = 0;
        int evicted = 0;
        for (CounterTable table : tables) {
            if (table != null) {
                evicted += table.sweep(SWEEP_SLOTS, newestEventMicros);
            }
        }
        evictions += evicted;
        return evicted;
    }

    /** Makes the next event number {@code last + 1}. */
    void continueAfter(long last) {
        shardSeq = last;
    }

    /**
     * Spreads the counters of these shards over {@code count} new ones. First every shard moves to the
     * newest layout any of them has. The old states must not be used again.
     */
    static ShardState[] spread(List<ShardState> from, int count) {
        ShardState newest = from.getFirst();
        long lastSeq = 0;
        long newestEvent = Long.MIN_VALUE;
        for (ShardState state : from) {
            newest = state.layoutVersion > newest.layoutVersion ? state : newest;
            lastSeq = Math.max(lastSeq, state.shardSeq);
            newestEvent = Math.max(newestEvent, state.newestEventMicros);
        }
        ShardState[] to = new ShardState[count];
        for (int i = 0; i < count; i++) {
            to[i] = new ShardState(newest.layout, newest.initialKeysPerTable);
            to[i].layoutVersion = newest.layoutVersion;
            to[i].shardSeq = lastSeq;
            to[i].newestEventMicros = newestEvent;
        }
        for (ShardState state : from) {
            state.switchTo(newest.layout, newest.layoutVersion);
            for (int t = 0; t < state.tables.length; t++) {
                int table = t;
                if (state.tables[t] != null) {
                    state.tables[t].copyKeysTo(key -> to[KeyHashing.shardOf(key, count)].tables[table]);
                }
            }
        }
        return to;
    }

    long shardSeq() {
        return shardSeq;
    }

    long layoutVersion() {
        return layoutVersion;
    }

    long evictions() {
        return evictions;
    }

    long distinctSkips() {
        long total = pastDistinctSkips;
        for (CounterTable table : tables) {
            total += table == null ? 0 : table.distinctSkips();
        }
        return total;
    }

    long outOfWindowDrops() {
        long total = pastOutOfWindowDrops;
        for (CounterTable table : tables) {
            total += table == null ? 0 : table.outOfWindowDrops();
        }
        return total;
    }

    long distinctPoolMisses() {
        long total = pastPoolMisses;
        for (CounterTable table : tables) {
            total += table == null ? 0 : table.distinctPoolMisses();
        }
        return total;
    }

    long newestEventMicros() {
        return newestEventMicros;
    }

    int keyCount() {
        int total = 0;
        for (CounterTable table : tables) {
            if (table != null) {
                total += table.keyCount();
            }
        }
        return total;
    }
}
