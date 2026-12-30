package io.github.airajena.prahari.core.shard;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.counter.CounterTable;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHashing;
import io.github.airajena.prahari.core.queue.QueueType;
import java.util.Arrays;
import java.util.List;

/**
 * All shards of one process. A key lives in shard {@code hash mod N} (unsigned), and only there.
 */
public final class ShardGroup implements AutoCloseable {

    private final Shard[] shards;

    public ShardGroup(int shardCount, CounterLayout layout, QueueType queueType, int queueCapacity) {
        this(shardCount, layout, queueType, queueCapacity, FaultHooks.NONE);
    }

    public ShardGroup(int shardCount, CounterLayout layout, QueueType queueType, int queueCapacity, FaultHooks hooks) {
        if (shardCount < 1) {
            throw new IllegalArgumentException("shardCount must be positive");
        }
        this.shards = new Shard[shardCount];
        for (int i = 0; i < shardCount; i++) {
            shards[i] = new Shard(i, layout, queueType.create(queueCapacity), hooks);
        }
    }

    /** Half the CPU cores, at least 2: leaves the other half for request handling and the journal. */
    public static int defaultShardCount() {
        return Math.max(2, Runtime.getRuntime().availableProcessors() / 2);
    }

    public int shardOf(long keyHash) {
        return KeyHashing.shardOf(keyHash, shards.length);
    }

    public Shard shard(int id) {
        return shards[id];
    }

    public int size() {
        return shards.length;
    }

    /**
     * Continues with the counters of a group that replayed the journal, which must not be used again.
     * Only before {@link #start}. The groups may have different sizes: keys then move to the shard they
     * now belong to.
     */
    public void takeOver(ShardGroup replayed) {
        List<ShardState> from = Arrays.stream(replayed.shards).map(Shard::state).toList();
        ShardState[] to =
                from.size() == shards.length ? from.toArray(new ShardState[0]) : ShardState.spread(from, shards.length);
        for (int i = 0; i < shards.length; i++) {
            shards[i].adopt(to[i]);
        }
    }

    /**
     * The table that a key belongs to, or {@code null} if its shard keeps no counters of that entity. Only before
     * {@link #start}.
     */
    public CounterTable table(EntityType entity, long keyHash) {
        return shards[shardOf(keyHash)].state().table(entity);
    }

    /** The newest layout version any shard has switched to. Only before {@link #start}. */
    public long newestLayoutVersion() {
        return Arrays.stream(shards)
                .mapToLong(s -> s.state().layoutVersion())
                .max()
                .orElseThrow();
    }

    /** By partition of the outcome feed, the last outcome in the counters, or -1. Only before {@link #start}. */
    public long[] feedOffsets() {
        long[] all = {};
        for (Shard shard : shards) {
            long[] its = shard.state().feedOffsets();
            int known = all.length;
            if (its.length > known) {
                all = Arrays.copyOf(all, its.length);
                Arrays.fill(all, known, its.length, -1);
            }
            for (int partition = 0; partition < its.length; partition++) {
                all[partition] = Math.max(all[partition], its[partition]);
            }
        }
        return all;
    }

    public void start() {
        for (Shard shard : shards) {
            shard.start();
        }
    }

    @Override
    public void close() {
        for (Shard shard : shards) {
            shard.close();
        }
    }
}
