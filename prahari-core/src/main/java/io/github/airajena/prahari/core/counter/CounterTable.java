package io.github.airajena.prahari.core.counter;

import io.github.airajena.prahari.core.Checkpoint;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.LongFunction;
import org.agrona.collections.Long2LongHashMap;

/**
 * All counters of one entity type inside one shard.
 *
 * <p>Keys are 64-bit hashes mapped to slot numbers. Each counter spec is a "column": one {@code
 * long[]} holding a 12-bucket ring per slot ({@code 12 * slot} to {@code 12 * slot + 11}). All
 * counters of the same window on a key share one bucket head (the absolute number of the newest
 * bucket).
 *
 * <p>The central operation is {@link #readAndAdd}: return every counter's value <em>before</em>
 * the event, then add the event. Time comes only from the event's timestamp, never from the wall
 * clock, so replaying the same events in the same order gives exactly the same values.
 *
 * <p>Not thread-safe. Exactly one thread (the shard owner) may use a table. In steady state (keys
 * already present, set pool warm) {@code readAndAdd} allocates nothing.
 */
public final class CounterTable {

    /** Idle keys are evicted after the 24 h window plus one 2 h bucket of grace (FR-20). */
    public static final long EVICT_AFTER_MICROS = 26L * 3_600_000_000L;

    public static final int DEFAULT_DISTINCT_CAP = 10_000;

    private static final int NO_SET = -1;
    private static final long FREE = Long.MIN_VALUE;

    private final EntityType entity;
    private final CounterSpec[] specs;
    private final Window[] windows;
    private final int[] windowOfSpec;
    private final boolean[][] addsAt;
    private final int distinctCap;

    private final Long2LongHashMap slotByKey;
    private int capacity;
    private int highWater;
    private int[] freeSlots;
    private int freeTop;

    private long[] keyHashes;
    private long[] lastEventMicros;
    private long[][] heads;
    private long[][] rings;
    private int[][] setHandles;
    private int[][] distinctEntries;
    private long[][] saturatedUntil;

    private final LongSetPool pool;
    private final UnionCounter union;

    private final long[] eventBucket;
    private final boolean[] dropped;
    private final long[] outOfWindowDrops;
    private long distinctSkips;
    private int sweepCursor;

    public CounterTable(EntityType entity, List<CounterSpec> specs, int initialCapacity) {
        this(entity, specs, initialCapacity, DEFAULT_DISTINCT_CAP);
    }

    public CounterTable(EntityType entity, List<CounterSpec> specs, int initialCapacity, int distinctCap) {
        if (initialCapacity < 1) {
            throw new IllegalArgumentException("initialCapacity must be positive");
        }
        if (specs.size() > 64) {
            throw new IllegalArgumentException("at most 64 counters per entity table");
        }
        this.entity = entity;
        this.specs = specs.toArray(new CounterSpec[0]);
        this.distinctCap = distinctCap;
        this.windows = windowsOf(entity, specs);
        this.windowOfSpec = windowIndexes(this.specs, windows);
        this.addsAt = addsByCheckpoint(this.specs);
        this.eventBucket = new long[windows.length];
        this.dropped = new boolean[windows.length];
        this.outOfWindowDrops = new long[windows.length];

        this.capacity = initialCapacity;
        this.slotByKey = new Long2LongHashMap(initialCapacity * 2, 0.5f, -1L);
        this.freeSlots = new int[16];
        this.keyHashes = new long[capacity];
        this.lastEventMicros = new long[capacity];
        Arrays.fill(lastEventMicros, FREE);
        this.heads = new long[windows.length][capacity];
        this.rings = new long[this.specs.length][];
        this.setHandles = new int[this.specs.length][];
        this.distinctEntries = new int[this.specs.length][];
        this.saturatedUntil = new long[this.specs.length][];
        for (int i = 0; i < this.specs.length; i++) {
            newColumn(i);
        }
        boolean hasDistinct = hasDistinct(this.specs);
        this.pool = new LongSetPool(hasDistinct ? initialCapacity : 0);
        this.union = hasDistinct ? new UnionCounter(distinctCap) : null;
    }

    /** Takes over {@code from}'s keys and shared columns. See {@link #withSpecs}. */
    private CounterTable(CounterTable from, List<CounterSpec> newSpecs) {
        this.entity = from.entity;
        this.specs = newSpecs.toArray(new CounterSpec[0]);
        this.distinctCap = from.distinctCap;
        this.windows = windowsOf(entity, newSpecs);
        this.windowOfSpec = windowIndexes(specs, windows);
        this.addsAt = addsByCheckpoint(specs);
        this.eventBucket = new long[windows.length];
        this.dropped = new boolean[windows.length];
        this.outOfWindowDrops = new long[windows.length];

        this.capacity = from.capacity;
        this.highWater = from.highWater;
        this.slotByKey = from.slotByKey;
        this.freeSlots = from.freeSlots;
        this.freeTop = from.freeTop;
        this.keyHashes = from.keyHashes;
        this.lastEventMicros = from.lastEventMicros;
        this.sweepCursor = from.sweepCursor;
        this.distinctSkips = from.distinctSkips;
        this.pool = from.pool;
        this.union = from.union != null ? from.union : hasDistinct(specs) ? new UnionCounter(distinctCap) : null;

        this.heads = new long[windows.length][];
        for (int w = 0; w < windows.length; w++) {
            int old = Arrays.asList(from.windows).indexOf(windows[w]);
            if (old >= 0) {
                heads[w] = from.heads[old];
                outOfWindowDrops[w] = from.outOfWindowDrops[old];
            } else {
                heads[w] = new long[capacity];
                for (int slot = 0; slot < highWater; slot++) {
                    if (lastEventMicros[slot] != FREE) {
                        heads[w][slot] = windows[w].bucketOf(lastEventMicros[slot]);
                    }
                }
            }
        }

        this.rings = new long[specs.length][];
        this.setHandles = new int[specs.length][];
        this.distinctEntries = new int[specs.length][];
        this.saturatedUntil = new long[specs.length][];
        for (int i = 0; i < from.specs.length; i++) {
            if (from.specs[i].kind() == CounterKind.DISTINCT && !newSpecs.contains(from.specs[i])) {
                for (int index = 0; index < highWater * Window.BUCKETS; index++) {
                    if (from.setHandles[i][index] != NO_SET) {
                        pool.release(from.setHandles[i][index]);
                    }
                }
            }
        }
        for (int i = 0; i < specs.length; i++) {
            int old = Arrays.asList(from.specs).indexOf(specs[i]);
            if (old >= 0) {
                rings[i] = from.rings[old];
                setHandles[i] = from.setHandles[old];
                distinctEntries[i] = from.distinctEntries[old];
                saturatedUntil[i] = from.saturatedUntil[old];
            } else {
                newColumn(i);
            }
        }
    }

    /**
     * Changes which counters are kept, for a rule-set publish (06 §4.4). Counters in both lists keep
     * their values, new counters start at zero for every key, and the others are dropped.
     *
     * <p>The returned table takes over this one's arrays, so this table must not be used again.
     */
    public CounterTable withSpecs(List<CounterSpec> newSpecs) {
        return new CounterTable(this, newSpecs);
    }

    /**
     * Copies every key into the table that {@code tableOf} gives for its hash. That table must keep the
     * same counters and not have the key yet.
     */
    public void copyKeysTo(LongFunction<CounterTable> tableOf) {
        for (int slot = 0; slot < highWater; slot++) {
            if (lastEventMicros[slot] != FREE) {
                tableOf.apply(keyHashes[slot]).copyKeyFrom(this, slot);
            }
        }
    }

    private void copyKeyFrom(CounterTable from, int fromSlot) {
        if (!Arrays.equals(specs, from.specs) || slotByKey.containsKey(from.keyHashes[fromSlot])) {
            throw new IllegalArgumentException("can only copy new keys between tables with the same counters");
        }
        int slot = slotFor(from.keyHashes[fromSlot], from.lastEventMicros[fromSlot]);
        for (int w = 0; w < windows.length; w++) {
            heads[w][slot] = from.heads[w][fromSlot];
        }
        int base = slot * Window.BUCKETS;
        int fromBase = fromSlot * Window.BUCKETS;
        for (int i = 0; i < specs.length; i++) {
            if (specs[i].kind() != CounterKind.DISTINCT) {
                System.arraycopy(from.rings[i], fromBase, rings[i], base, Window.BUCKETS);
                continue;
            }
            for (int p = 0; p < Window.BUCKETS; p++) {
                int fromHandle = from.setHandles[i][fromBase + p];
                if (fromHandle == NO_SET) {
                    continue;
                }
                int handle = pool.acquire();
                setHandles[i][base + p] = handle;
                for (long value : from.pool.cells(fromHandle)) {
                    if (value != 0) {
                        pool.add(handle, value);
                    }
                }
            }
            distinctEntries[i][slot] = from.distinctEntries[i][fromSlot];
            saturatedUntil[i][slot] = from.saturatedUntil[i][fromSlot];
        }
    }

    private void newColumn(int i) {
        if (specs[i].kind() == CounterKind.DISTINCT) {
            setHandles[i] = new int[capacity * Window.BUCKETS];
            Arrays.fill(setHandles[i], NO_SET);
            distinctEntries[i] = new int[capacity];
            saturatedUntil[i] = new long[capacity];
            Arrays.fill(saturatedUntil[i], Long.MIN_VALUE);
        } else {
            rings[i] = new long[capacity * Window.BUCKETS];
        }
    }

    private static Window[] windowsOf(EntityType entity, List<CounterSpec> specs) {
        List<Window> used = new ArrayList<>();
        for (CounterSpec spec : specs) {
            if (spec.entity() != entity) {
                throw new IllegalArgumentException(spec + " does not belong to the " + entity + " table");
            }
            if (!used.contains(spec.window())) {
                used.add(spec.window());
            }
        }
        return used.toArray(new Window[0]);
    }

    private static int[] windowIndexes(CounterSpec[] specs, Window[] windows) {
        int[] indexes = new int[specs.length];
        for (int i = 0; i < specs.length; i++) {
            indexes[i] = Arrays.asList(windows).indexOf(specs[i].window());
        }
        return indexes;
    }

    private static boolean[][] addsByCheckpoint(CounterSpec[] specs) {
        boolean[][] adds = new boolean[Checkpoint.values().length][specs.length];
        for (int i = 0; i < specs.length; i++) {
            adds[specs[i].checkpoint().ordinal()][i] = true;
        }
        return adds;
    }

    private static boolean hasDistinct(CounterSpec[] specs) {
        return Arrays.stream(specs).anyMatch(s -> s.kind() == CounterKind.DISTINCT);
    }

    /**
     * Reads every counter of a key as it was before this event, then adds the event to the counters
     * of the event's checkpoint.
     *
     * @param keyHash the key, from {@link KeyHashing}
     * @param eventMicros the event's receive time in epoch microseconds
     * @param checkpoint the event's checkpoint; only counters of this checkpoint are added to
     * @param amountPaise added to SUM counters
     * @param distinctValue added to DISTINCT counters (the payer's key hash)
     * @param out receives one value per spec, in {@link #specs()} order
     * @return a bit mask with bit {@code i} set if distinct counter {@code i} is saturated; its value
     *     in {@code out} is then the cap
     */
    public long readAndAdd(
            long keyHash, long eventMicros, Checkpoint checkpoint, long amountPaise, long distinctValue, long[] out) {
        int slot = moveTo(keyHash, eventMicros);
        long saturatedMask = read(slot, out);
        add(slot, checkpoint, amountPaise, distinctValue);
        return saturatedMask;
    }

    /** Like {@link #readAndAdd}, but without reading, which is most of the work. For recovery. */
    public void add(long keyHash, long eventMicros, Checkpoint checkpoint, long amountPaise, long distinctValue) {
        add(moveTo(keyHash, eventMicros), checkpoint, amountPaise, distinctValue);
    }

    /** Finds the key's slot and moves its windows forward to this event. */
    private int moveTo(long keyHash, long eventMicros) {
        int slot = slotFor(keyHash, eventMicros);
        if (eventMicros > lastEventMicros[slot]) {
            lastEventMicros[slot] = eventMicros;
        }

        for (int w = 0; w < windows.length; w++) {
            long bucket = windows[w].bucketOf(eventMicros);
            eventBucket[w] = bucket;
            long head = heads[w][slot];
            if (bucket > head) {
                advance(slot, w, head, bucket);
                dropped[w] = false;
            } else if (bucket <= head - Window.BUCKETS) {
                dropped[w] = true;
                outOfWindowDrops[w]++;
            } else {
                dropped[w] = false;
            }
        }
        return slot;
    }

    private long read(int slot, long[] out) {
        long saturatedMask = 0L;
        for (int i = 0; i < specs.length; i++) {
            if (specs[i].kind() == CounterKind.DISTINCT) {
                if (saturatedUntil[i][slot] > heads[windowOfSpec[i]][slot]) {
                    saturatedMask |= 1L << i;
                    out[i] = distinctCap;
                } else {
                    out[i] = distinctCount(i, slot);
                }
            } else {
                out[i] = ringSum(rings[i], slot);
            }
        }
        return saturatedMask;
    }

    private void add(int slot, Checkpoint checkpoint, long amountPaise, long distinctValue) {
        boolean[] adds = addsAt[checkpoint.ordinal()];
        for (int i = 0; i < specs.length; i++) {
            int w = windowOfSpec[i];
            if (!adds[i] || dropped[w]) {
                continue;
            }
            long bucket = eventBucket[w];
            int index = slot * Window.BUCKETS + Window.ringPosition(bucket);
            switch (specs[i].kind()) {
                case COUNT -> rings[i][index]++;
                case SUM -> rings[i][index] += amountPaise;
                case DISTINCT -> addDistinct(i, slot, index, bucket, distinctValue);
            }
        }
    }

    /**
     * Evicts up to {@code maxSlots} slots' worth of idle keys, continuing where the previous call
     * stopped. A key is idle when it had no event for {@link #EVICT_AFTER_MICROS} of event time, so
     * all its counters are already zero and evicting it never changes a value.
     *
     * @param newestEventMicros the newest event time the shard has seen
     * @return how many keys were evicted
     */
    public int sweep(int maxSlots, long newestEventMicros) {
        int evicted = 0;
        for (int n = 0; n < maxSlots && highWater > 0; n++) {
            if (sweepCursor >= highWater) {
                sweepCursor = 0;
            }
            int slot = sweepCursor++;
            long last = lastEventMicros[slot];
            if (last != FREE && newestEventMicros - last > EVICT_AFTER_MICROS) {
                evict(slot);
                evicted++;
            }
        }
        return evicted;
    }

    public EntityType entity() {
        return entity;
    }

    public List<CounterSpec> specs() {
        return List.of(specs);
    }

    public int keyCount() {
        return slotByKey.size();
    }

    /** About how much memory this table takes, for limits. */
    public long memoryBytes() {
        long perKey = 2 * Long.BYTES + (long) windows.length * Long.BYTES;
        perKey += 4 * 2 * Long.BYTES; // the map from key to slot, at most a quarter full after it grew
        for (CounterSpec spec : specs) {
            perKey += spec.kind() == CounterKind.DISTINCT
                    ? Window.BUCKETS * Integer.BYTES + Integer.BYTES + Long.BYTES
                    : Window.BUCKETS * Long.BYTES;
        }
        return capacity * perKey + pool.memoryBytes();
    }

    /** Events dropped because they were older than the whole window, per window in use. */
    public long outOfWindowDrops() {
        long total = 0;
        for (long d : outOfWindowDrops) {
            total += d;
        }
        return total;
    }

    /** Distinct values skipped because a key reached the cap (FR-21). */
    public long distinctSkips() {
        return distinctSkips;
    }

    /** Times the distinct-set pool had to allocate a new array. */
    public long distinctPoolMisses() {
        return pool.misses();
    }

    private int slotFor(long keyHash, long eventMicros) {
        long existing = slotByKey.get(keyHash);
        if (existing != -1L) {
            return (int) existing;
        }
        int slot;
        if (freeTop > 0) {
            slot = freeSlots[--freeTop];
        } else {
            if (highWater == capacity) {
                grow(capacity * 2);
            }
            slot = highWater++;
        }
        slotByKey.put(keyHash, slot);
        keyHashes[slot] = keyHash;
        lastEventMicros[slot] = eventMicros;
        for (int w = 0; w < windows.length; w++) {
            heads[w][slot] = windows[w].bucketOf(eventMicros);
        }
        return slot;
    }

    /** Moves a window's head forward, zeroing the buckets that fall out of the window. */
    private void advance(int slot, int w, long head, long newHead) {
        long steps = Math.min(newHead - head, Window.BUCKETS);
        for (long k = 1; k <= steps; k++) {
            int position = Window.ringPosition(newHead - steps + k);
            int index = slot * Window.BUCKETS + position;
            for (int i = 0; i < specs.length; i++) {
                if (windowOfSpec[i] != w) {
                    continue;
                }
                if (specs[i].kind() == CounterKind.DISTINCT) {
                    releaseSet(i, slot, index);
                } else {
                    rings[i][index] = 0L;
                }
            }
        }
        heads[w][slot] = newHead;
    }

    private void addDistinct(int spec, int slot, int index, long bucket, long value) {
        int handle = setHandles[spec][index];
        if (handle != NO_SET && pool.contains(handle, value)) {
            return;
        }
        if (distinctEntries[spec][slot] >= distinctCap) {
            // Skipped values make the count too low until this bucket leaves the window.
            saturatedUntil[spec][slot] = Math.max(saturatedUntil[spec][slot], bucket + Window.BUCKETS);
            distinctSkips++;
            return;
        }
        if (handle == NO_SET) {
            handle = pool.acquire();
            setHandles[spec][index] = handle;
        }
        pool.add(handle, value);
        distinctEntries[spec][slot]++;
    }

    private long distinctCount(int spec, int slot) {
        int base = slot * Window.BUCKETS;
        int nonEmpty = 0;
        int onlyHandle = NO_SET;
        for (int p = 0; p < Window.BUCKETS; p++) {
            int handle = setHandles[spec][base + p];
            if (handle != NO_SET && pool.size(handle) > 0) {
                nonEmpty++;
                onlyHandle = handle;
            }
        }
        if (nonEmpty == 0) {
            return 0;
        }
        if (nonEmpty == 1) {
            return pool.size(onlyHandle);
        }
        long count = 0;
        for (int p = 0; p < Window.BUCKETS; p++) {
            int handle = setHandles[spec][base + p];
            if (handle != NO_SET) {
                count += union.addAll(pool.cells(handle));
            }
        }
        union.clear();
        return count;
    }

    private static long ringSum(long[] ring, int slot) {
        int base = slot * Window.BUCKETS;
        long sum = 0;
        for (int p = 0; p < Window.BUCKETS; p++) {
            sum += ring[base + p];
        }
        return sum;
    }

    private void releaseSet(int spec, int slot, int index) {
        int handle = setHandles[spec][index];
        if (handle != NO_SET) {
            distinctEntries[spec][slot] -= pool.size(handle);
            pool.release(handle);
            setHandles[spec][index] = NO_SET;
        }
    }

    private void evict(int slot) {
        int base = slot * Window.BUCKETS;
        for (int i = 0; i < specs.length; i++) {
            if (specs[i].kind() == CounterKind.DISTINCT) {
                for (int p = 0; p < Window.BUCKETS; p++) {
                    releaseSet(i, slot, base + p);
                }
                distinctEntries[i][slot] = 0;
                saturatedUntil[i][slot] = Long.MIN_VALUE;
            } else {
                Arrays.fill(rings[i], base, base + Window.BUCKETS, 0L);
            }
        }
        slotByKey.remove(keyHashes[slot]);
        lastEventMicros[slot] = FREE;
        if (freeTop == freeSlots.length) {
            freeSlots = Arrays.copyOf(freeSlots, freeTop * 2);
        }
        freeSlots[freeTop++] = slot;
    }

    private void grow(int newCapacity) {
        keyHashes = Arrays.copyOf(keyHashes, newCapacity);
        lastEventMicros = Arrays.copyOf(lastEventMicros, newCapacity);
        Arrays.fill(lastEventMicros, capacity, newCapacity, FREE);
        for (int w = 0; w < windows.length; w++) {
            heads[w] = Arrays.copyOf(heads[w], newCapacity);
        }
        for (int i = 0; i < specs.length; i++) {
            if (specs[i].kind() == CounterKind.DISTINCT) {
                setHandles[i] = Arrays.copyOf(setHandles[i], newCapacity * Window.BUCKETS);
                Arrays.fill(setHandles[i], capacity * Window.BUCKETS, newCapacity * Window.BUCKETS, NO_SET);
                distinctEntries[i] = Arrays.copyOf(distinctEntries[i], newCapacity);
                saturatedUntil[i] = Arrays.copyOf(saturatedUntil[i], newCapacity);
                Arrays.fill(saturatedUntil[i], capacity, newCapacity, Long.MIN_VALUE);
            } else {
                rings[i] = Arrays.copyOf(rings[i], newCapacity * Window.BUCKETS);
            }
        }
        capacity = newCapacity;
    }
}
