package io.github.airajena.prahari.core.counter;

import io.github.airajena.prahari.core.snapshot.SnapshotInput;
import io.github.airajena.prahari.core.snapshot.SnapshotOutput;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

/**
 * One distinct counter for the keys of one page: how many different values each key saw in its window.
 *
 * <p>Each key has one set of values, and each value remembers only the newest bucket it was seen in. Next to it
 * is the number of values per bucket. When a bucket leaves the window, exactly the values that count there are
 * gone, so the total is always known and reading it costs nothing. Values that have left stay in the set until
 * it is full, and are then thrown out together.
 */
final class DistinctColumn {

    private final long[][] cells;
    private final int[] used;
    private final int[] live;
    private final int[] perBucket;
    private final long[] saturatedUntil;

    DistinctColumn(int slots) {
        cells = new long[slots][];
        used = new int[slots];
        live = new int[slots];
        perBucket = new int[slots * Window.BUCKETS];
        saturatedUntil = new long[slots];
        Arrays.fill(saturatedUntil, Long.MIN_VALUE);
    }

    /** Different values in the window. Too low if {@link #isSaturated}. */
    int count(int slot) {
        return live[slot];
    }

    /** {@code true} while a bucket is in the window in which a value was skipped because of the cap. */
    boolean isSaturated(int slot, long head) {
        return saturatedUntil[slot] > head;
    }

    /**
     * @param head the newest bucket of the key; {@code bucket} is in the window that ends there
     * @return {@code false} if the value is new and the key already has {@code cap} others
     */
    boolean add(int slot, long rawValue, long bucket, long head, int cap, PayerCells pool) {
        long value = PayerCells.nonZero(rawValue);
        long[] mine = cells[slot];
        int at = mine == null ? -1 : PayerCells.find(mine, value);
        if (at >= 0 && isLive(mine[at + 1], head)) {
            long before = mine[at + 1];
            if (bucket > before) {
                mine[at + 1] = bucket;
                perBucket[indexOf(slot, before)]--;
                perBucket[indexOf(slot, bucket)]++;
            }
            return true;
        }
        if (live[slot] >= cap) {
            leftOut(slot, bucket);
            return false;
        }
        if (at < 0) {
            if (mine == null || PayerCells.isFull(mine, used[slot])) {
                mine = rebuild(slot, live[slot] + 1, head, pool);
                at = PayerCells.find(mine, value);
            }
            at = -1 - at;
            mine[at] = value;
            used[slot]++;
        }
        mine[at + 1] = bucket;
        live[slot]++;
        perBucket[indexOf(slot, bucket)]++;
        return true;
    }

    /** A value of this bucket is not in the set, so the count is too low until the bucket leaves the window. */
    void leftOut(int slot, long bucket) {
        saturatedUntil[slot] = Math.max(saturatedUntil[slot], bucket + Window.BUCKETS);
    }

    /**
     * Finds the values that another column does not have, or knows only from an older bucket.
     *
     * @param oldest the first bucket that matters
     * @param other {@code null} if there is none
     */
    void missing(int slot, long oldest, DistinctColumn other, int otherSlot, List<KeyHistory.Cell> out) {
        long lastLeftOut = saturatedUntil[slot] - Window.BUCKETS;
        if (saturatedUntil[slot] != Long.MIN_VALUE
                && lastLeftOut >= oldest
                && (other == null || other.saturatedUntil[otherSlot] < saturatedUntil[slot])) {
            out.add(new KeyHistory.Cell(lastLeftOut, CounterTable.MANY_PAYERS));
        }
        long[] mine = cells[slot];
        long[] theirs = other == null ? null : other.cells[otherSlot];
        for (int i = 0; mine != null && i < mine.length; i += 2) {
            if (mine[i] == 0 || mine[i + 1] < oldest) {
                continue;
            }
            int at = theirs == null ? -1 : PayerCells.find(theirs, mine[i]);
            if (at < 0 || theirs[at + 1] < mine[i + 1]) {
                out.add(new KeyHistory.Cell(mine[i + 1], mine[i]));
            }
        }
    }

    private static boolean isLive(long bucket, long head) {
        return bucket > head - Window.BUCKETS;
    }

    private static int indexOf(int slot, long bucket) {
        return slot * Window.BUCKETS + Window.ringPosition(bucket);
    }

    /** Moves the values that still count to an array that fits. */
    private long[] rebuild(int slot, int values, long head, PayerCells pool) {
        long[] old = cells[slot];
        long[] fresh = pool.take(PayerCells.cellsFor(values));
        int moved = 0;
        if (old != null) {
            for (int i = 0; i < old.length; i += 2) {
                if (old[i] != 0 && isLive(old[i + 1], head)) {
                    int at = -1 - PayerCells.find(fresh, old[i]);
                    fresh[at] = old[i];
                    fresh[at + 1] = old[i + 1];
                    moved++;
                }
            }
            pool.release(old);
        }
        cells[slot] = fresh;
        used[slot] = moved;
        return fresh;
    }

    /** The window now ends at {@code newHead}. */
    void advance(int slot, long oldHead, long newHead, PayerCells pool) {
        long[] mine = cells[slot];
        if (mine == null) {
            return;
        }
        for (long bucket = Math.max(oldHead, newHead - Window.BUCKETS) + 1; bucket <= newHead; bucket++) {
            int index = indexOf(slot, bucket);
            live[slot] -= perBucket[index];
            perBucket[index] = 0;
        }
        if (live[slot] == 0) {
            releaseCells(slot, pool);
        } else if (mine.length > 2 * PayerCells.MIN_CELLS && live[slot] * 16L < mine.length) {
            rebuild(slot, live[slot], newHead, pool); // after a rush, do not keep the big array
        }
    }

    private void releaseCells(int slot, PayerCells pool) {
        if (cells[slot] != null) {
            pool.release(cells[slot]);
            cells[slot] = null;
            used[slot] = 0;
        }
    }

    void clear(int slot, PayerCells pool) {
        releaseCells(slot, pool);
        live[slot] = 0;
        Arrays.fill(perBucket, slot * Window.BUCKETS, (slot + 1) * Window.BUCKETS, 0);
        saturatedUntil[slot] = Long.MIN_VALUE;
    }

    void copy(int slot, DistinctColumn from, int fromSlot, PayerCells pool) {
        long[] theirs = from.cells[fromSlot];
        if (theirs != null) {
            cells[slot] = pool.take(theirs.length / 2);
            System.arraycopy(theirs, 0, cells[slot], 0, theirs.length);
        }
        used[slot] = from.used[fromSlot];
        live[slot] = from.live[fromSlot];
        System.arraycopy(from.perBucket, fromSlot * Window.BUCKETS, perBucket, slot * Window.BUCKETS, Window.BUCKETS);
        saturatedUntil[slot] = from.saturatedUntil[fromSlot];
    }

    /**
     * Writes the values that count: how many, then each value and its bucket. The top bit of the number says
     * that the end of a saturation comes first.
     */
    void save(int slot, long head, SnapshotOutput out) {
        boolean saturated = isSaturated(slot, head);
        ByteBuffer start = out.room(Integer.BYTES + Long.BYTES);
        start.putInt(live[slot] | (saturated ? Integer.MIN_VALUE : 0));
        if (saturated) {
            start.putLong(saturatedUntil[slot]);
        }
        if (live[slot] == 0) {
            return;
        }
        long[] mine = cells[slot];
        for (int i = 0; i < mine.length; i += 2) {
            if (mine[i] != 0 && isLive(mine[i + 1], head)) {
                out.room(2 * Long.BYTES).putLong(mine[i]).putLong(mine[i + 1]);
            }
        }
    }

    /** Reads what {@link #save} wrote into an empty slot. */
    void load(int slot, SnapshotInput in, PayerCells pool) {
        int start = in.getInt();
        if (start < 0) {
            saturatedUntil[slot] = in.getLong();
        }
        int values = start & Integer.MAX_VALUE;
        if (values == 0) {
            return;
        }
        long[] mine = pool.take(PayerCells.cellsFor(values));
        for (int i = 0; i < values; i++) {
            long value = in.getLong();
            int at = -1 - PayerCells.find(mine, value);
            mine[at] = value;
            mine[at + 1] = in.getLong();
            perBucket[indexOf(slot, mine[at + 1])]++;
        }
        cells[slot] = mine;
        used[slot] = values;
        live[slot] = values;
    }

    /** Gives every array back. This column must not be used again. */
    void releaseAll(PayerCells pool) {
        for (int slot = 0; slot < cells.length; slot++) {
            releaseCells(slot, pool);
        }
    }
}
