package io.github.airajena.prahari.core.counter;

import java.util.Arrays;

/**
 * Hash tables from a {@code long} value to the newest bucket it was seen in, for distinct counters. Each is a
 * plain {@code long[]}: value, bucket, value, bucket, and so on, with a power of two of such cells.
 *
 * <p>The arrays come from one free list per size, so in steady state filling, growing and releasing them
 * creates no garbage. Only when a free list is empty a new array is made, which {@link #misses} counts.
 *
 * <p>Value {@code 0} marks an empty cell, so a real {@code 0} must go through {@link #nonZero}. Values are
 * 64-bit hashes, so the tiny chance of a clash is accepted.
 *
 * <p>Not thread-safe: every counter table has its own.
 */
final class PayerCells {

    static final int MIN_CELLS = 4;
    static final int MAX_CELLS = 1 << 20;

    private static final long ZERO_SUBSTITUTE = 0x9E3779B97F4A7C15L;
    private static final int SIZES =
            Integer.numberOfTrailingZeros(MAX_CELLS) - Integer.numberOfTrailingZeros(MIN_CELLS) + 1;

    private final long[][][] free = new long[SIZES][16][];
    private final int[] freeTop = new int[SIZES];
    private long misses;
    private long allocatedCells;

    /** @param smallest how many arrays of the smallest size to make now, so that they are not misses later */
    PayerCells(int smallest) {
        for (int i = 0; i < smallest; i++) {
            putBack(new long[2 * MIN_CELLS]);
        }
        allocatedCells = (long) smallest * MIN_CELLS;
    }

    static long nonZero(long value) {
        return value == 0 ? ZERO_SUBSTITUTE : value;
    }

    /** {@code true} if one more value would make this array so full that searching gets slow. */
    static boolean isFull(long[] cells, int used) {
        return (used + 1) * 3L > cells.length; // two thirds of the cells
    }

    /** The smallest size with room for this many values and some more. */
    static int cellsFor(int values) {
        int cells = MIN_CELLS;
        while (values * 8L > cells * 5L) {
            cells *= 2;
        }
        return cells;
    }

    /** Position of a value, or {@code -1 - position} of the empty cell where it belongs. Its bucket is next to it. */
    static int find(long[] cells, long value) {
        int mask = cells.length - 1;
        // Multiply, then use the top bits: spreads the bits of the value over the whole array.
        int i = (int) ((value * 0x9E3779B97F4A7C15L) >>> (65 - Integer.numberOfTrailingZeros(cells.length))) * 2;
        while (true) {
            long cell = cells[i];
            if (cell == value) {
                return i;
            }
            if (cell == 0) {
                return -1 - i;
            }
            i = (i + 2) & mask;
        }
    }

    /** An empty array. */
    long[] take(int cells) {
        int size = sizeOf(cells);
        if (freeTop[size] > 0) {
            long[] array = free[size][--freeTop[size]];
            free[size][freeTop[size]] = null;
            return array;
        }
        misses++;
        allocatedCells += cells;
        return new long[2 * cells];
    }

    /** Takes an array back and empties it. */
    void release(long[] array) {
        Arrays.fill(array, 0);
        putBack(array);
    }

    private void putBack(long[] array) {
        int size = sizeOf(array.length / 2);
        if (freeTop[size] == free[size].length) {
            free[size] = Arrays.copyOf(free[size], freeTop[size] * 2);
        }
        free[size][freeTop[size]++] = array;
    }

    private static int sizeOf(int cells) {
        return Integer.numberOfTrailingZeros(cells) - Integer.numberOfTrailingZeros(MIN_CELLS);
    }

    long misses() {
        return misses;
    }

    /** About how much memory the arrays take. They are never given back. */
    long memoryBytes() {
        return allocatedCells * 2 * Long.BYTES;
    }
}
