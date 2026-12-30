package io.github.airajena.prahari.core.counter;

import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.snapshot.SnapshotInput;
import io.github.airajena.prahari.core.snapshot.SnapshotOutput;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import org.agrona.collections.Long2LongHashMap;

/**
 * All counters of one entity type inside one shard.
 *
 * <p>Keys are 64-bit hashes mapped to slot numbers. Slots live in pages of {@link #PAGE_SLOTS}, and each page
 * has one "column" per counter: for a count or sum one {@code long[]} with a 12-bucket ring per slot, for a
 * distinct counter a {@link DistinctColumn}. A new key that finds no free slot adds a page, so nothing is ever
 * copied, and growing never holds up the shard for long.
 *
 * <p>The central operation is {@link #readAndAdd}: return every counter's value <em>before</em>
 * the event, then add the event. Time comes only from the event's timestamp, never from the wall
 * clock, so replaying the same events in the same order gives exactly the same values.
 *
 * <p>A snapshot shows the table as it was when it began, although events go on: whoever wants to change a page
 * that is not copied yet copies it first ({@link #startSnapshot}).
 *
 * <p>Not thread-safe. Exactly one thread (the shard owner) may use a table. In steady state (keys
 * already present, payer sets warm) {@code readAndAdd} allocates nothing.
 */
public final class CounterTable {

    /** Idle keys are evicted after the 24 h window plus one 2 h bucket of grace (FR-20). */
    public static final long EVICT_AFTER_MICROS = 26L * 3_600_000_000L;

    /**
     * Instead of a payer: this payee has so many that nobody counts them. Its distinct counters read as
     * saturated, which is what they would soon be.
     */
    public static final long MANY_PAYERS = 0;

    public static final int DEFAULT_DISTINCT_CAP = 10_000;

    /** Keys per page. Making a page takes some 10 µs, which is the longest that growing holds up an event. */
    static final int PAGE_SLOTS = 256;

    private static final int PAGE_SHIFT = Integer.numberOfTrailingZeros(PAGE_SLOTS);
    private static final int INDEX_PARTS = 64;
    private static final int INDEX_SHIFT = Long.SIZE - Integer.numberOfTrailingZeros(INDEX_PARTS);
    private static final long FREE = Long.MIN_VALUE;

    /**
     * One counter from the publish that brought it until the one that drops it. The same counter in a later
     * rule set is another object, so nobody takes the old values for its own.
     */
    private static final class Column {
        private final CounterSpec spec;

        Column(CounterSpec spec) {
            this.spec = spec;
        }
    }

    /** The counters of {@link #PAGE_SLOTS} keys. */
    private static final class Page {
        private final long[] keyHashes = new long[PAGE_SLOTS];
        private final long[] lastEventMicros = new long[PAGE_SLOTS];
        private Column[] columns = {};
        /** Per column, or {@code null} for a distinct counter: 12 buckets for each key. */
        private long[][] rings = {};
        /** Per column, or {@code null} for a count or sum. */
        private DistinctColumn[] distinct = {};
        /** The last snapshot that has this page. */
        private long savedIn;

        Page() {
            Arrays.fill(lastEventMicros, FREE);
        }

        /** Keeps the columns that are in both lists, starts the new ones at zero and drops the others. */
        void changeTo(Column[] next, PayerCells pool) {
            long[][] nextRings = new long[next.length][];
            DistinctColumn[] nextDistinct = new DistinctColumn[next.length];
            for (int i = 0; i < next.length; i++) {
                int old = indexOf(columns, next[i]);
                if (old >= 0) {
                    nextRings[i] = rings[old];
                    nextDistinct[i] = distinct[old];
                } else if (next[i].spec.kind() == CounterKind.DISTINCT) {
                    nextDistinct[i] = new DistinctColumn(PAGE_SLOTS);
                } else {
                    nextRings[i] = new long[PAGE_SLOTS * Window.BUCKETS];
                }
            }
            for (int i = 0; i < columns.length; i++) {
                if (distinct[i] != null && indexOf(next, columns[i]) < 0) {
                    distinct[i].releaseAll(pool);
                }
            }
            columns = next;
            rings = nextRings;
            distinct = nextDistinct;
        }

        private static int indexOf(Column[] columns, Column column) {
            for (int i = 0; i < columns.length; i++) {
                if (columns[i] == column) {
                    return i;
                }
            }
            return -1;
        }
    }

    private final EntityType entity;
    private final Column[] columns;
    private final List<CounterSpec> specs;
    private final Window[] windows;
    private final int[] windowOfColumn;
    private final boolean[][] addsAt;
    private final int distinctCap;

    private final Long2LongHashMap[] slotByKey;
    private Page[] pages;
    private int pageCount;
    private int highWater;
    private int keyCount;
    private int[] freeSlots;
    private int freeTop;
    private final PayerCells pool;

    private final long[] eventBucket;
    private final long[] heads;
    private final boolean[] dropped;
    private long outOfWindowDrops;
    private long distinctSkips;
    private int sweepCursor;

    private SnapshotOutput snapshot;
    private long snapshotNumber;
    /** Pages from here on are newer than the snapshot, so they are not in it. 0 without a snapshot. */
    private int snapshotPages;

    private int nextToSave;

    public CounterTable(EntityType entity, List<CounterSpec> specs, int initialCapacity) {
        this(entity, specs, initialCapacity, DEFAULT_DISTINCT_CAP);
    }

    /** @param initialCapacity keys to make room for now. More are always possible */
    public CounterTable(EntityType entity, List<CounterSpec> specs, int initialCapacity, int distinctCap) {
        this(entity, specs.stream().map(Column::new).toArray(Column[]::new), distinctCap, null, initialCapacity);
        if (initialCapacity < 1) {
            throw new IllegalArgumentException("initialCapacity must be positive");
        }
        int wanted = Math.ceilDiv(initialCapacity, PAGE_SLOTS);
        while (pageCount < wanted) {
            addPage();
        }
    }

    /** @param from the table whose keys to take over, or {@code null} */
    private CounterTable(EntityType entity, Column[] columns, int distinctCap, CounterTable from, int capacity) {
        if (columns.length > 64) {
            throw new IllegalArgumentException("at most 64 counters per entity table");
        }
        this.entity = entity;
        this.columns = columns;
        this.specs = Arrays.stream(columns).map(c -> c.spec).toList();
        this.distinctCap = distinctCap;
        this.windows = windowsOf(entity, specs);
        this.windowOfColumn = specs.stream()
                .mapToInt(s -> Arrays.asList(windows).indexOf(s.window()))
                .toArray();
        this.addsAt = addsByType(specs);
        this.eventBucket = new long[windows.length];
        this.heads = new long[windows.length];
        this.dropped = new boolean[windows.length];
        if (from == null) {
            slotByKey = new Long2LongHashMap[INDEX_PARTS];
            for (int i = 0; i < INDEX_PARTS; i++) {
                slotByKey[i] = new Long2LongHashMap(Math.max(8, 2 * capacity / INDEX_PARTS), 0.5f, -1L);
            }
            pages = new Page[16];
            freeSlots = new int[16];
            boolean hasDistinct = specs.stream().anyMatch(s -> s.kind() == CounterKind.DISTINCT);
            pool = new PayerCells(hasDistinct ? capacity : 0);
        } else {
            slotByKey = from.slotByKey;
            pages = from.pages;
            pageCount = from.pageCount;
            highWater = from.highWater;
            keyCount = from.keyCount;
            freeSlots = from.freeSlots;
            freeTop = from.freeTop;
            pool = from.pool;
            outOfWindowDrops = from.outOfWindowDrops;
            distinctSkips = from.distinctSkips;
            sweepCursor = from.sweepCursor;
            snapshotNumber = from.snapshotNumber;
        }
    }

    /**
     * Changes which counters are kept, for a rule-set publish (06 §4.4). Counters in both lists keep
     * their values, new counters start at zero for every key, and the others are dropped.
     *
     * <p>Takes the same short time however many keys there are, because each page changes only when it is used
     * next. The returned table takes over this one's pages, so this table must not be used again.
     */
    public CounterTable withSpecs(List<CounterSpec> newSpecs) {
        Column[] next = newSpecs.stream()
                .map(spec -> {
                    int old = specs.indexOf(spec);
                    return old >= 0 ? columns[old] : new Column(spec);
                })
                .toArray(Column[]::new);
        return new CounterTable(entity, next, distinctCap, this, 0);
    }

    /**
     * Copies every key into the table that {@code tableOf} gives for its hash. That table must keep the
     * same counters and not have the key yet.
     */
    public void copyKeysTo(LongFunction<CounterTable> tableOf) {
        for (int slot = 0; slot < highWater; slot++) {
            Page page = pageOf(slot);
            int s = slot % PAGE_SLOTS;
            if (page.lastEventMicros[s] != FREE) {
                tableOf.apply(page.keyHashes[s]).copyKeyFrom(this, page, s);
            }
        }
    }

    private void copyKeyFrom(CounterTable from, Page fromPage, int fromS) {
        long keyHash = fromPage.keyHashes[fromS];
        if (!specs.equals(from.specs) || indexPart(keyHash).containsKey(keyHash)) {
            throw new IllegalArgumentException("can only copy new keys between tables with the same counters");
        }
        int slot = slotFor(keyHash, fromPage.lastEventMicros[fromS]);
        Page page = pageOf(slot);
        int s = slot % PAGE_SLOTS;
        for (int i = 0; i < columns.length; i++) {
            if (page.distinct[i] != null) {
                page.distinct[i].copy(s, fromPage.distinct[i], fromS, pool);
            } else {
                System.arraycopy(
                        fromPage.rings[i], fromS * Window.BUCKETS, page.rings[i], s * Window.BUCKETS, Window.BUCKETS);
            }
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

    private static boolean[][] addsByType(List<CounterSpec> specs) {
        boolean[][] adds = new boolean[EventType.values().length][specs.size()];
        for (int i = 0; i < specs.size(); i++) {
            adds[specs.get(i).event().ordinal()][i] = true;
        }
        return adds;
    }

    /**
     * Reads every counter of a key as it was before this event, then adds the event to the counters
     * of the event's type.
     *
     * @param keyHash the key, from {@link KeyHashing}
     * @param eventMicros the event's receive time in epoch microseconds
     * @param type only counters of this type are added to
     * @param amountPaise added to SUM counters
     * @param distinctValue added to DISTINCT counters (the payer's key hash), or {@link #MANY_PAYERS}
     * @param out receives one value per spec, in {@link #specs()} order
     * @return a bit mask with bit {@code i} set if distinct counter {@code i} is saturated; its value
     *     in {@code out} is then the cap
     */
    public long readAndAdd(
            long keyHash, long eventMicros, EventType type, long amountPaise, long distinctValue, long[] out) {
        return readAndAdd(keyHash, eventMicros, type, 1, amountPaise, distinctValue, out);
    }

    /** Like the other one, but for {@code count} events of the same buckets at once. */
    public long readAndAdd(
            long keyHash,
            long eventMicros,
            EventType type,
            long count,
            long amountPaise,
            long distinctValue,
            long[] out) {
        int slot = slotFor(keyHash, eventMicros);
        Page page = pageOf(slot);
        int s = slot % PAGE_SLOTS;
        moveTo(page, s, eventMicros);
        long saturatedMask = read(page, s, distinctValue == MANY_PAYERS, out);
        add(page, s, type, count, amountPaise, distinctValue);
        return saturatedMask;
    }

    /** Like {@link #readAndAdd}, but without reading. For recovery. */
    public void add(long keyHash, long eventMicros, EventType type, long amountPaise, long distinctValue) {
        add(keyHash, eventMicros, type, 1, amountPaise, distinctValue);
    }

    /** Adds {@code count} events of the same buckets at once. {@code amountPaise} is their sum. */
    public void add(long keyHash, long eventMicros, EventType type, long count, long amountPaise, long distinctValue) {
        int slot = slotFor(keyHash, eventMicros);
        Page page = pageOf(slot);
        int s = slot % PAGE_SLOTS;
        moveTo(page, s, eventMicros);
        add(page, s, type, count, amountPaise, distinctValue);
    }

    /** Adds what a counter has missed, unless it is out of the window by now or the counter is no longer kept. */
    public void add(KeyHistory missed) {
        int i = specs.indexOf(missed.counter());
        if (i < 0) {
            return;
        }
        int slot = slotFor(missed.keyHash(), missed.newestMicros());
        Page page = pageOf(slot);
        int s = slot % PAGE_SLOTS;
        if (missed.newestMicros() > page.lastEventMicros[s]) {
            moveTo(page, s, missed.newestMicros());
        }
        long head = missed.counter().window().bucketOf(page.lastEventMicros[s]);
        for (KeyHistory.Cell cell : missed.cells()) {
            long bucket = cell.bucket();
            if (bucket <= head - Window.BUCKETS || bucket > head) {
                continue;
            }
            if (page.distinct[i] == null) {
                page.rings[i][s * Window.BUCKETS + Window.ringPosition(bucket)] += cell.value();
            } else if (cell.value() == MANY_PAYERS) {
                page.distinct[i].leftOut(s, bucket);
            } else if (!page.distinct[i].add(s, cell.value(), bucket, head, distinctCap, pool)) {
                distinctSkips++;
            }
        }
    }

    /**
     * Compares every counter of every key with the same one in another table.
     *
     * @param others gives the other table for a key, or {@code null}. It has counted a part of the same events
     * @param nowMicros the next event comes no earlier. What it would not see any more is left out
     * @param out receives what this table has counted and the other one has not
     */
    public void forEachMissing(LongFunction<CounterTable> others, long nowMicros, Consumer<KeyHistory> out) {
        for (int slot = 0; slot < highWater; slot++) {
            Page page = pageOf(slot);
            int s = slot % PAGE_SLOTS;
            if (page.lastEventMicros[s] == FREE) {
                continue;
            }
            long keyHash = page.keyHashes[s];
            CounterTable other = others.apply(keyHash);
            for (int i = 0; i < columns.length; i++) {
                List<KeyHistory.Cell> missing = missing(page, s, i, other, nowMicros);
                for (int from = 0; from < missing.size(); from += KeyHistory.MAX_CELLS) {
                    int to = Math.min(missing.size(), from + KeyHistory.MAX_CELLS);
                    out.accept(new KeyHistory(
                            columns[i].spec, keyHash, page.lastEventMicros[s], missing.subList(from, to)));
                }
            }
        }
    }

    private List<KeyHistory.Cell> missing(Page page, int s, int i, CounterTable other, long nowMicros) {
        Window window = windows[windowOfColumn[i]];
        long head = window.bucketOf(page.lastEventMicros[s]);
        long oldest = Math.max(head, window.bucketOf(nowMicros)) - Window.BUCKETS + 1;
        long keyHash = page.keyHashes[s];
        int theirI = other == null ? -1 : other.specs.indexOf(columns[i].spec);
        int theirSlot = theirI < 0 ? -1 : (int) other.indexPart(keyHash).get(keyHash);
        Page theirs = theirSlot < 0 ? null : other.pageOf(theirSlot);
        int theirS = theirSlot % PAGE_SLOTS;

        List<KeyHistory.Cell> missing = new ArrayList<>();
        if (page.distinct[i] != null) {
            page.distinct[i].missing(s, oldest, theirs == null ? null : theirs.distinct[theirI], theirS, missing);
            return missing;
        }
        long theirHead = theirs == null ? Long.MIN_VALUE : window.bucketOf(theirs.lastEventMicros[theirS]);
        for (long bucket = oldest; bucket <= head; bucket++) {
            int position = Window.ringPosition(bucket);
            long value = page.rings[i][s * Window.BUCKETS + position];
            if (bucket <= theirHead && bucket > theirHead - Window.BUCKETS) {
                value -= theirs.rings[theirI][theirS * Window.BUCKETS + position];
            }
            if (value > 0) {
                missing.add(new KeyHistory.Cell(bucket, value));
            }
        }
        return missing;
    }

    /** Moves the key's windows forward to this event. The newest bucket is always that of the newest event. */
    private void moveTo(Page page, int s, long eventMicros) {
        long last = page.lastEventMicros[s];
        for (int w = 0; w < windows.length; w++) {
            long bucket = windows[w].bucketOf(eventMicros);
            long head = windows[w].bucketOf(last);
            eventBucket[w] = bucket;
            heads[w] = Math.max(head, bucket);
            dropped[w] = bucket <= head - Window.BUCKETS;
            if (bucket > head) {
                advance(page, s, w, head, bucket);
            } else if (dropped[w]) {
                outOfWindowDrops++;
            }
        }
        if (eventMicros > last) {
            page.lastEventMicros[s] = eventMicros;
        }
    }

    /** Empties the buckets that fall out of the window. */
    private void advance(Page page, int s, int w, long oldHead, long newHead) {
        long first = Math.max(oldHead, newHead - Window.BUCKETS) + 1;
        for (int i = 0; i < columns.length; i++) {
            if (windowOfColumn[i] != w) {
                continue;
            }
            if (page.distinct[i] != null) {
                page.distinct[i].advance(s, oldHead, newHead, pool);
                continue;
            }
            for (long bucket = first; bucket <= newHead; bucket++) {
                page.rings[i][s * Window.BUCKETS + Window.ringPosition(bucket)] = 0;
            }
        }
    }

    private long read(Page page, int s, boolean manyPayers, long[] out) {
        long saturatedMask = 0L;
        for (int i = 0; i < columns.length; i++) {
            DistinctColumn distinct = page.distinct[i];
            if (distinct == null) {
                out[i] = ringSum(page.rings[i], s * Window.BUCKETS);
            } else if (manyPayers || distinct.isSaturated(s, heads[windowOfColumn[i]])) {
                saturatedMask |= 1L << i;
                out[i] = distinctCap;
            } else {
                out[i] = distinct.count(s);
            }
        }
        return saturatedMask;
    }

    private static long ringSum(long[] ring, int base) {
        long sum = 0;
        for (int p = 0; p < Window.BUCKETS; p++) {
            sum += ring[base + p];
        }
        return sum;
    }

    private void add(Page page, int s, EventType type, long count, long amountPaise, long distinctValue) {
        boolean[] adds = addsAt[type.ordinal()];
        for (int i = 0; i < columns.length; i++) {
            int w = windowOfColumn[i];
            if (!adds[i] || dropped[w]) {
                continue;
            }
            int index = s * Window.BUCKETS + Window.ringPosition(eventBucket[w]);
            switch (columns[i].spec.kind()) {
                case COUNT -> page.rings[i][index] += count;
                case SUM -> page.rings[i][index] += amountPaise;
                case DISTINCT -> {
                    if (distinctValue != MANY_PAYERS
                            && !page.distinct[i].add(s, distinctValue, eventBucket[w], heads[w], distinctCap, pool)) {
                        distinctSkips++;
                    }
                }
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
            Page page = pageOf(slot);
            long last = page.lastEventMicros[slot % PAGE_SLOTS];
            if (last != FREE && newestEventMicros - last > EVICT_AFTER_MICROS) {
                evict(page, slot);
                evicted++;
            }
        }
        return evicted;
    }

    private void evict(Page page, int slot) {
        saveBeforeChange(slot);
        int s = slot % PAGE_SLOTS;
        for (int i = 0; i < columns.length; i++) {
            if (page.distinct[i] != null) {
                page.distinct[i].clear(s, pool);
            } else {
                Arrays.fill(page.rings[i], s * Window.BUCKETS, (s + 1) * Window.BUCKETS, 0L);
            }
        }
        long keyHash = page.keyHashes[s];
        indexPart(keyHash).remove(keyHash);
        keyCount--;
        page.lastEventMicros[s] = FREE;
        if (freeTop == freeSlots.length) {
            freeSlots = Arrays.copyOf(freeSlots, freeTop * 2);
        }
        freeSlots[freeTop++] = slot;
    }

    /**
     * Begins a snapshot of the table as it is now. Then call {@link #snapshotStep} until it returns
     * {@code false}, with any events in between. Do not call {@link #withSpecs} meanwhile.
     */
    public void startSnapshot(SnapshotOutput out) {
        snapshot = out;
        snapshotNumber++;
        snapshotPages = pageCount;
        nextToSave = 0;
    }

    /** Copies the next page that no event has touched yet. Returns {@code false} if none is left. */
    public boolean snapshotStep() {
        while (nextToSave < snapshotPages) {
            int page = nextToSave++;
            if (pages[page].savedIn != snapshotNumber) {
                save(page);
                return true;
            }
        }
        stopSnapshot();
        return false;
    }

    public void stopSnapshot() {
        snapshotPages = 0;
        snapshot = null;
    }

    private void saveBeforeChange(int slot) {
        int page = slot >> PAGE_SHIFT;
        if (page < snapshotPages && pages[page].savedIn != snapshotNumber) {
            save(page);
        }
    }

    /** Writes the entity, the number of keys, and per key its hash, its last event and its counters. */
    private void save(int number) {
        long from = System.nanoTime();
        Page page = pageOf(number << PAGE_SHIFT);
        page.savedIn = snapshotNumber;
        int keys = 0;
        for (long last : page.lastEventMicros) {
            keys += last == FREE ? 0 : 1;
        }
        if (keys > 0) {
            snapshot.room(3).put(entity.code()).putShort((short) keys);
        }
        for (int s = 0; s < PAGE_SLOTS && keys > 0; s++) {
            long last = page.lastEventMicros[s];
            if (last == FREE) {
                continue;
            }
            snapshot.room(2 * Long.BYTES).putLong(page.keyHashes[s]).putLong(last);
            for (int i = 0; i < columns.length; i++) {
                if (page.distinct[i] != null) {
                    page.distinct[i].save(s, windows[windowOfColumn[i]].bucketOf(last), snapshot);
                } else {
                    saveRing(page.rings[i], s * Window.BUCKETS);
                }
            }
        }
        snapshot.held(System.nanoTime() - from);
    }

    /** Most buckets are empty, so it writes one bit for each of them, and then only the others. */
    private void saveRing(long[] ring, int base) {
        ByteBuffer out = snapshot.room(Short.BYTES + Window.BUCKETS * Long.BYTES);
        int start = out.position();
        out.putShort((short) 0);
        int filled = 0;
        for (int p = 0; p < Window.BUCKETS; p++) {
            long value = ring[base + p];
            if (value != 0) {
                filled |= 1 << p;
                out.putLong(value);
            }
        }
        out.putShort(start, (short) filled);
    }

    /** Adds the keys of one page that {@link #save} wrote, after its entity. The table must keep the same counters. */
    public void loadPage(SnapshotInput in) {
        for (int keys = in.getShort(); keys > 0; keys--) {
            int slot = slotFor(in.getLong(), in.getLong());
            Page page = pageOf(slot);
            int s = slot % PAGE_SLOTS;
            for (int i = 0; i < columns.length; i++) {
                if (page.distinct[i] != null) {
                    page.distinct[i].load(s, in, pool);
                    continue;
                }
                int filled = in.getShort();
                for (int p = 0; p < Window.BUCKETS; p++) {
                    if ((filled & 1 << p) != 0) {
                        page.rings[i][s * Window.BUCKETS + p] = in.getLong();
                    }
                }
            }
        }
    }

    public EntityType entity() {
        return entity;
    }

    public List<CounterSpec> specs() {
        return specs;
    }

    public int keyCount() {
        return keyCount;
    }

    /** About how much memory this table takes, for limits. */
    public long memoryBytes() {
        long perKey = 2 * Long.BYTES;
        perKey += 4 * 2 * Long.BYTES; // the index from key to slot, at most a quarter full after it grew
        for (CounterSpec spec : specs) {
            perKey += spec.kind() == CounterKind.DISTINCT
                    ? Window.BUCKETS * Integer.BYTES + 4 * Integer.BYTES + Long.BYTES
                    : Window.BUCKETS * Long.BYTES;
        }
        return (long) pageCount * PAGE_SLOTS * perKey + pool.memoryBytes();
    }

    /** Events dropped because they were older than the whole window, counted once per window in use. */
    public long outOfWindowDrops() {
        return outOfWindowDrops;
    }

    /** Distinct values skipped because a key reached the cap (FR-21). */
    public long distinctSkips() {
        return distinctSkips;
    }

    /** Times a set for a distinct counter had to be allocated, because none of that size was free. */
    public long distinctPoolMisses() {
        return pool.misses();
    }

    /** Hashes are random in every bit. The shard number comes from the low ones, so this uses the high ones. */
    private Long2LongHashMap indexPart(long keyHash) {
        return slotByKey[(int) (keyHash >>> INDEX_SHIFT)];
    }

    private Page pageOf(int slot) {
        Page page = pages[slot >> PAGE_SHIFT];
        if (page.columns != columns) {
            page.changeTo(columns, pool);
        }
        return page;
    }

    private int slotFor(long keyHash, long eventMicros) {
        Long2LongHashMap index = indexPart(keyHash);
        long existing = index.get(keyHash);
        if (existing != -1L) {
            saveBeforeChange((int) existing);
            return (int) existing;
        }
        int slot;
        if (freeTop > 0) {
            slot = freeSlots[--freeTop];
        } else {
            slot = highWater++;
            if (slot >> PAGE_SHIFT == pageCount) {
                addPage();
            }
        }
        saveBeforeChange(slot);
        index.put(keyHash, slot);
        keyCount++;
        Page page = pages[slot >> PAGE_SHIFT];
        page.keyHashes[slot % PAGE_SLOTS] = keyHash;
        page.lastEventMicros[slot % PAGE_SLOTS] = eventMicros;
        return slot;
    }

    private void addPage() {
        if (pageCount == pages.length) {
            pages = Arrays.copyOf(pages, pageCount * 2);
        }
        Page page = new Page();
        page.changeTo(columns, pool);
        pages[pageCount++] = page;
    }
}
