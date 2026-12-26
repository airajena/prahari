package io.github.airajena.prahari.core.shard;

import io.github.airajena.prahari.core.FaultHooks;
import io.github.airajena.prahari.core.counter.KeyHashing;
import io.github.airajena.prahari.core.queue.QueueType;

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
