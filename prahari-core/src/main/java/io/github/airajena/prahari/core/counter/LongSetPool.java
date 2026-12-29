package io.github.airajena.prahari.core.counter;

import java.util.Arrays;

/**
 * Pooled open-addressing hash sets of {@code long} values, used for distinct counters.
 *
 * <p>A set is identified by an {@code int} handle that never changes, even when the set grows.
 * Backing arrays come from per-size free lists, so in steady state adding to, growing and releasing
 * sets creates no garbage. A new array is allocated only when a free list is empty, and that is
 * counted in {@link #misses()}.
 *
 * <p>Value {@code 0} marks an empty cell, so a real value of {@code 0} is stored as {@link
 * #ZERO_SUBSTITUTE}. Values are 64-bit hashes, so the tiny chance of a clash is accepted.
 *
 * <p>Not thread-safe: each shard owns its own pool.
 */
final class LongSetPool {

    static final long ZERO_SUBSTITUTE = 0x9E3779B97F4A7C15L;
    static final int MIN_CAPACITY = 8;
    static final int MAX_CAPACITY = 32_768;

    private static final int CLASSES =
            Integer.numberOfTrailingZeros(MAX_CAPACITY) - Integer.numberOfTrailingZeros(MIN_CAPACITY) + 1;

    private long[][] setArrays = new long[64][];
    private int[] setSizes = new int[64];
    private int handleCount;
    private int[] freeHandles = new int[64];
    private int freeHandleTop;

    private final long[][][] freeArrays = new long[CLASSES][][];
    private final int[] freeArrayTop = new int[CLASSES];

    private long misses;
    private long allocatedCells;

    /**
     * @param prefilledSmallSets how many minimum-size arrays to create up front, so warm-up doesn't
     *     count as pool misses
     */
    LongSetPool(int prefilledSmallSets) {
        for (int c = 0; c < CLASSES; c++) {
            freeArrays[c] = new long[16][];
        }
        for (int i = 0; i < prefilledSmallSets; i++) {
            pushFreeArray(new long[MIN_CAPACITY]);
        }
        allocatedCells = (long) prefilledSmallSets * MIN_CAPACITY;
    }

    /** Returns a handle to a new, empty set. */
    int acquire() {
        int handle;
        if (freeHandleTop > 0) {
            handle = freeHandles[--freeHandleTop];
        } else {
            if (handleCount == setArrays.length) {
                setArrays = Arrays.copyOf(setArrays, handleCount * 2);
                setSizes = Arrays.copyOf(setSizes, handleCount * 2);
            }
            handle = handleCount++;
        }
        setArrays[handle] = takeArray(MIN_CAPACITY);
        setSizes[handle] = 0;
        return handle;
    }

    /** Empties the set and returns its array and handle to the pool. */
    void release(int handle) {
        long[] array = setArrays[handle];
        Arrays.fill(array, 0L);
        pushFreeArray(array);
        setArrays[handle] = null;
        setSizes[handle] = 0;
        if (freeHandleTop == freeHandles.length) {
            freeHandles = Arrays.copyOf(freeHandles, freeHandleTop * 2);
        }
        freeHandles[freeHandleTop++] = handle;
    }

    int size(int handle) {
        return setSizes[handle];
    }

    boolean contains(int handle, long value) {
        long v = value == 0 ? ZERO_SUBSTITUTE : value;
        long[] table = setArrays[handle];
        int mask = table.length - 1;
        int i = indexFor(v, table.length);
        while (true) {
            long cell = table[i];
            if (cell == 0) {
                return false;
            }
            if (cell == v) {
                return true;
            }
            i = (i + 1) & mask;
        }
    }

    /**
     * Adds a value.
     *
     * @return {@code true} if the value was not already present
     * @throws IllegalStateException if the set is at {@link #MAX_CAPACITY} and half full
     */
    boolean add(int handle, long value) {
        long v = value == 0 ? ZERO_SUBSTITUTE : value;
        if (contains(handle, v)) {
            return false;
        }
        long[] table = setArrays[handle];
        if ((setSizes[handle] + 1) * 2 > table.length) {
            table = grow(handle);
        }
        insert(table, v);
        setSizes[handle]++;
        return true;
    }

    /** The raw backing array, for iteration. Cells equal to {@code 0} are empty. */
    long[] cells(int handle) {
        return setArrays[handle];
    }

    long misses() {
        return misses;
    }

    /** About how much memory the sets take. Arrays are never given back. */
    long memoryBytes() {
        return allocatedCells * Long.BYTES + setArrays.length * (long) (Long.BYTES + Integer.BYTES);
    }

    private long[] grow(int handle) {
        long[] old = setArrays[handle];
        if (old.length >= MAX_CAPACITY) {
            throw new IllegalStateException("distinct set is full at " + setSizes[handle] + " entries");
        }
        long[] bigger = takeArray(old.length * 2);
        for (long cell : old) {
            if (cell != 0) {
                insert(bigger, cell);
            }
        }
        Arrays.fill(old, 0L);
        pushFreeArray(old);
        setArrays[handle] = bigger;
        return bigger;
    }

    private static void insert(long[] table, long v) {
        int mask = table.length - 1;
        int i = indexFor(v, table.length);
        while (table[i] != 0) {
            i = (i + 1) & mask;
        }
        table[i] = v;
    }

    static int indexFor(long v, int capacity) {
        // Multiply-shift: spreads the bits of v across the index, then keeps the top log2(capacity).
        return (int) ((v * 0x9E3779B97F4A7C15L) >>> (64 - Integer.numberOfTrailingZeros(capacity)));
    }

    private long[] takeArray(int capacity) {
        int c = classOf(capacity);
        if (freeArrayTop[c] > 0) {
            long[] array = freeArrays[c][--freeArrayTop[c]];
            freeArrays[c][freeArrayTop[c]] = null;
            return array;
        }
        misses++;
        allocatedCells += capacity;
        return new long[capacity];
    }

    private void pushFreeArray(long[] array) {
        int c = classOf(array.length);
        if (freeArrayTop[c] == freeArrays[c].length) {
            freeArrays[c] = Arrays.copyOf(freeArrays[c], freeArrayTop[c] * 2);
        }
        freeArrays[c][freeArrayTop[c]++] = array;
    }

    private static int classOf(int capacity) {
        return Integer.numberOfTrailingZeros(capacity) - Integer.numberOfTrailingZeros(MIN_CAPACITY);
    }
}
