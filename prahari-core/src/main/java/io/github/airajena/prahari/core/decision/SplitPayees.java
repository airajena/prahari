package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import io.github.airajena.prahari.core.counter.Window;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * The payees that get too many payments for one shard (FR-57). Each has one part on every shard, and a payment
 * goes to only one part: always the same one for the same payer.
 *
 * <p>A part has its own counters. {@link PayeeMerger} adds what the other parts counted, a few milliseconds later.
 */
final class SplitPayees {

    /** Payments that belong into the same buckets of every window. */
    record Slice(long bucket, EventType type) {

        static Slice of(long micros, EventType type) {
            // The buckets of the longer windows are whole numbers of these.
            return new Slice(Window.ONE_MINUTE.bucketOf(micros), type);
        }
    }

    /** What some payments of one slice add up to. */
    record Sum(long newestMicros, long count, long amountPaise) {

        Sum plus(Sum other) {
            return new Sum(
                    Math.max(newestMicros, other.newestMicros), count + other.count, amountPaise + other.amountPaise);
        }
    }

    /** One split payee. */
    static final class Parts {
        private final long[] keyHashes;
        private final Map<Slice, Sum>[] notMerged;

        @SuppressWarnings({"unchecked", "rawtypes"})
        private Parts(String payeeId, int shardCount) {
            keyHashes = new long[shardCount];
            notMerged = new Map[shardCount];
            for (int i = 0; i < shardCount; i++) {
                keyHashes[i] = KeyHashing.payeePart(payeeId, i, shardCount);
                notMerged[i] = new HashMap<>();
            }
        }

        int count() {
            return keyHashes.length;
        }

        /** The part, which is also the shard, that payments of this user go to. */
        int partOf(long payerHash) {
            // The lower bits decide about the user's own shard.
            return KeyHashing.shardOf(payerHash >>> 32, keyHashes.length);
        }

        long keyHash(int part) {
            return keyHashes[part];
        }

        /** A shard has counted this payment, so the other parts must hear of it. */
        void counted(int part, long receiveMicros, EventType type, long amountPaise) {
            Map<Slice, Sum> sums = notMerged[part];
            synchronized (sums) {
                sums.merge(Slice.of(receiveMicros, type), new Sum(receiveMicros, 1, amountPaise), Sum::plus);
            }
        }

        /** What a part has counted since the last call. */
        Map<Slice, Sum> take(int part) {
            Map<Slice, Sum> sums = notMerged[part];
            synchronized (sums) {
                Map<Slice, Sum> taken = Map.copyOf(sums);
                sums.clear();
                return taken;
            }
        }
    }

    private final Map<String, Parts> byId = new HashMap<>();

    SplitPayees(Collection<String> payeeIds, int shardCount) {
        if (shardCount > 1) {
            payeeIds.forEach(id -> byId.put(id, new Parts(id, shardCount)));
        }
    }

    /** {@code null} if this payee is an ordinary one. */
    Parts find(String payeeId) {
        return byId.isEmpty() ? null : byId.get(payeeId);
    }

    /** The keys that the shards count this payee under. */
    long[] keysOf(String payeeId) {
        Parts parts = find(payeeId);
        return parts == null ? new long[] {KeyHashing.payee(payeeId)} : parts.keyHashes.clone();
    }

    Collection<Parts> all() {
        return byId.values();
    }
}
