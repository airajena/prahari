package io.github.airajena.prahari.core.counter;

/**
 * Counts the size of the union of several sets without allocating.
 *
 * <p>It keeps one reusable scratch hash set and remembers which cells it filled, so clearing
 * afterwards only touches those cells instead of the whole table.
 */
final class UnionCounter {

    private final long[] table;
    private final int[] touched;
    private int touchedCount;

    /** @param maxDistinct the largest union size this counter must handle */
    UnionCounter(int maxDistinct) {
        int capacity = Integer.highestOneBit(Math.max(maxDistinct, 1)) << 2;
        table = new long[capacity];
        touched = new int[maxDistinct];
    }

    /** Adds every value of a pooled set. Returns how many were new. */
    int addAll(long[] cells) {
        int added = 0;
        for (long cell : cells) {
            if (cell != 0 && add(cell)) {
                added++;
            }
        }
        return added;
    }

    /** Forgets every value added since the last clear. */
    void clear() {
        for (int i = 0; i < touchedCount; i++) {
            table[touched[i]] = 0;
        }
        touchedCount = 0;
    }

    private boolean add(long v) {
        int mask = table.length - 1;
        int i = LongSetPool.indexFor(v, table.length);
        while (true) {
            long cell = table[i];
            if (cell == 0) {
                if (touchedCount == touched.length) {
                    // More distinct values than the cap allows can't happen: the table never stores
                    // more than the cap. Treat it as a bug rather than silently miscounting.
                    throw new IllegalStateException("union exceeds " + touched.length + " values");
                }
                table[i] = v;
                touched[touchedCount++] = i;
                return true;
            }
            if (cell == v) {
                return false;
            }
            i = (i + 1) & mask;
        }
    }
}
