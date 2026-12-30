package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.counter.KeyHistory;

/**
 * A counter was told what it had not counted before it was kept (03 §14.4).
 *
 * @param sequence from the same row of numbers as decision IDs
 * @param ruleSetVersion the rule set whose counters the shard had to keep
 * @param shardTouch the one shard and key that it was added to
 */
public record BackfillRecord(
        long sequence,
        long receiveMicros,
        long ruleSetVersion,
        KeyHistory missed,
        ShardTouch shardTouch,
        long handedOffNanos)
        implements JournalRecord {}
