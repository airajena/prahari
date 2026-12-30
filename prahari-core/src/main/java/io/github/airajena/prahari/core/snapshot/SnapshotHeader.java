package io.github.airajena.prahari.core.snapshot;

import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.shard.CounterLayout;
import java.util.List;

/**
 * Which moment in a shard's life a snapshot shows.
 *
 * @param bootId the run of the process that wrote it, as in the headers of its journal files
 * @param shardCount how many shards that run had
 * @param shardSeq the last event that is in the counters
 * @param newestEventMicros the newest receive time the shard had seen
 * @param layoutVersion the rule-set version whose counters the shard kept
 * @param keys how many keys follow, for each {@link EntityType} in order
 * @param feedOffsets by partition of the outcome feed, the last outcome that is in the counters, or -1
 */
public record SnapshotHeader(
        long bootId,
        int shardCount,
        int shardId,
        long shardSeq,
        long newestEventMicros,
        long layoutVersion,
        CounterLayout layout,
        List<Integer> keys,
        List<Long> feedOffsets) {

    public SnapshotHeader {
        keys = List.copyOf(keys);
        feedOffsets = List.copyOf(feedOffsets);
        if (keys.size() != EntityType.values().length) {
            throw new IllegalArgumentException("one key count per entity type, not " + keys);
        }
    }
}
