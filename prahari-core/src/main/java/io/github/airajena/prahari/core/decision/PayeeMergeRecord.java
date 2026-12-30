package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.Checkpoint;

/**
 * One part of a split payee was told what the other parts have counted (03 §14.2).
 *
 * @param sequence from the same row of numbers as decision IDs
 * @param ruleSetVersion the rule set whose counters the shard had to keep
 * @param eventMicros the newest receive time of the payments it stands for. They all belong into the same buckets
 * @param count how many payments
 * @param amountPaise their sum
 * @param shardTouch the one shard and key that it was added to
 */
public record PayeeMergeRecord(
        long sequence,
        long receiveMicros,
        long ruleSetVersion,
        long eventMicros,
        Checkpoint checkpoint,
        long count,
        long amountPaise,
        ShardTouch shardTouch,
        long handedOffNanos)
        implements JournalRecord {}
