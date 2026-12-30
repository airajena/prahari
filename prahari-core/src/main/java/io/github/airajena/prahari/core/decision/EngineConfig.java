package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.shard.ShardGroup;
import java.util.Objects;
import java.util.Set;

/**
 * Sizes fixed for the life of an engine. Settings that change with a rule publish are in {@link
 * io.github.airajena.prahari.core.rule.RuleSetConfig} instead.
 *
 * @param shardQueueCapacity messages waiting per shard before requests are turned away
 * @param journalCapacity decisions that may be waiting for the journal, finished or not
 * @param splitPayees IDs of payees that get so many payments that their counters are spread over all shards. Their
 *     distinct payers are not counted any more: they read as saturated
 */
public record EngineConfig(
        int shardCount, QueueType queueType, int shardQueueCapacity, int journalCapacity, Set<String> splitPayees) {

    public EngineConfig {
        Objects.requireNonNull(queueType, "queueType");
        splitPayees = Set.copyOf(splitPayees);
        if (shardCount < 1) {
            throw new IllegalArgumentException("shardCount must be positive");
        }
    }

    public EngineConfig(int shardCount, QueueType queueType, int shardQueueCapacity, int journalCapacity) {
        this(shardCount, queueType, shardQueueCapacity, journalCapacity, Set.of());
    }

    public EngineConfig withSplitPayees(Set<String> payeeIds) {
        return new EngineConfig(shardCount, queueType, shardQueueCapacity, journalCapacity, payeeIds);
    }

    public static EngineConfig defaults() {
        return new EngineConfig(ShardGroup.defaultShardCount(), QueueType.DEFAULT, 4_096, 65_536);
    }
}
