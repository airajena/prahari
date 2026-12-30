package io.github.airajena.prahari.core.shard;

import io.github.airajena.prahari.core.counter.EntityType;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/**
 * Finds the keys that take a large part of a shard's messages, in a small fixed amount of memory (FR-56).
 *
 * <p>This is the Space-Saving method. It counts only {@link #TRACKED} keys. A key without a place takes the
 * one of the key with the lowest count, and also that count, because it may itself have been thrown out
 * before. So a count is never too low, and what was taken over tells by how much it may be too high. Every key
 * with more than 1/64 of all hits is sure to have a place.
 *
 * <p>To cost next to nothing it looks at one message in {@link #SAMPLE_EVERY}. It starts again every 10 seconds.
 * Only the shard's owner thread may use it, except for {@link #latest}.
 */
final class HotKeys {

    static final int TRACKED = 64;
    static final int SAMPLE_EVERY = 8;
    static final long INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(10);
    /** How many keys {@link #latest} has at most. */
    static final int SHOWN = 10;

    /** Fewer hits than this can be chance. */
    private static final int MIN_HITS = 10;

    private final long[] keyHashes = new long[TRACKED];
    private final long[] hits = new long[TRACKED];
    private final long[] takenOver = new long[TRACKED];
    private final EntityType[] entities = new EntityType[TRACKED];
    private final String[] names = new String[TRACKED];
    private int used;
    private long sampled;
    private long sinceNanos;
    private boolean started;

    private volatile List<HotKey> latest = List.of();

    /** Counts the keys of one message. */
    void sample(ShardRequest message) {
        sampled++;
        for (int k = 0; k < message.keyCount(); k++) {
            if (message.name(k) != null) {
                hit(message.entity(k), message.keyHash(k), message.name(k));
            }
        }
    }

    private void hit(EntityType entity, long keyHash, String name) {
        int lowest = 0;
        for (int i = 0; i < used; i++) {
            if (keyHashes[i] == keyHash) {
                hits[i]++;
                return;
            }
            if (hits[i] < hits[lowest]) {
                lowest = i;
            }
        }
        int place = used < TRACKED ? used++ : lowest;
        takenOver[place] = hits[place];
        hits[place]++;
        keyHashes[place] = keyHash;
        entities[place] = entity;
        names[place] = name;
    }

    /** Call often. Publishes the result every 10 seconds, also when there was no message. */
    void tick(long nowNanos) {
        if (!started) {
            started = true;
            sinceNanos = nowNanos;
        } else if (nowNanos - sinceNanos >= INTERVAL_NANOS) {
            latest = top();
            Arrays.fill(hits, 0);
            Arrays.fill(names, null);
            used = 0;
            sampled = 0;
            sinceNanos = nowNanos;
        }
    }

    private List<HotKey> top() {
        return IntStream.range(0, used)
                .filter(i -> hits[i] - takenOver[i] >= MIN_HITS)
                .mapToObj(i -> new HotKey(entities[i], names[i], (double) (hits[i] - takenOver[i]) / sampled))
                .sorted(Comparator.comparingDouble(HotKey::share).reversed())
                .limit(SHOWN)
                .toList();
    }

    /** The hottest keys of the last full 10 seconds, the hottest first. Any thread may ask. */
    List<HotKey> latest() {
        return latest;
    }
}
