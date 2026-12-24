package io.github.airajena.prahari.core.shard;

import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.CounterTable;
import io.github.airajena.prahari.core.counter.EntityType;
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
    private final int maxValues;
    private long shardSeq;
    private long newestEventMicros = Long.MIN_VALUE;
    private int sinceSweep;

    ShardState(CounterLayout layout, int initialKeysPerTable) {
        for (EntityType entity : EntityType.values()) {
            List<CounterSpec> specs = layout.specsFor(entity);
            if (!specs.isEmpty()) {
                tables[entity.ordinal()] = new CounterTable(entity, specs, initialKeysPerTable);
            }
        }
        this.maxValues = layout.maxSpecsPerEntity();
    }

    /** Applies one event: reads and adds every key, in order. Returns the event's {@code shardSeq}. */
    long apply(ShardRequest request) {
        long seq = ++shardSeq;
        long micros = request.eventMicros();
        if (micros > newestEventMicros) {
            newestEventMicros = micros;
        }
        for (int k = 0; k < request.keyCount(); k++) {
            CounterTable table = tables[request.entity(k).ordinal()];
            long mask = 0;
            if (table != null) {
                mask = table.readAndAdd(
                        request.keyHash(k),
                        micros,
                        request.checkpoint(),
                        request.amountPaise(),
                        request.payerHash(),
                        request.valuesOut(k));
            }
            request.saturatedMask(k, mask);
        }
        return seq;
    }

    /** Called after each message: runs a sweep step every {@link #BUSY_SWEEP_EVERY} messages. */
    void afterMessage() {
        if (++sinceSweep >= BUSY_SWEEP_EVERY) {
            sweepStep();
        }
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
        return evicted;
    }

    /** Throws on the caller's thread if the request cannot hold this shard's replies. */
    void checkFits(ShardRequest request) {
        if (request.valuesPerKey() < maxValues) {
            throw new IllegalArgumentException(
                    "request holds " + request.valuesPerKey() + " values per key, layout needs " + maxValues);
        }
    }

    long shardSeq() {
        return shardSeq;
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
