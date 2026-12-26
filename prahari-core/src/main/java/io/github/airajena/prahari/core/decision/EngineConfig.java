package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.shard.ShardGroup;
import java.util.Objects;

/**
 * Sizes fixed for the life of an engine. Settings that change with a rule publish are in {@link
 * io.github.airajena.prahari.core.rule.RuleSetConfig} instead.
 *
 * @param shardQueueCapacity messages waiting per shard before requests are turned away
 * @param journalCapacity decisions that may be waiting for the journal, finished or not
 */
public record EngineConfig(int shardCount, QueueType queueType, int shardQueueCapacity, int journalCapacity) {

    public EngineConfig {
        Objects.requireNonNull(queueType, "queueType");
        if (shardCount < 1) {
            throw new IllegalArgumentException("shardCount must be positive");
        }
    }

    public static EngineConfig defaults() {
        return new EngineConfig(ShardGroup.defaultShardCount(), QueueType.DEFAULT, 4_096, 65_536);
    }
}
