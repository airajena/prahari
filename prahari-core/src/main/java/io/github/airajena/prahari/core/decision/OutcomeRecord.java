package io.github.airajena.prahari.core.decision;

import java.util.List;

/**
 * An outcome was counted.
 *
 * @param sequence from the same row of numbers as decision IDs
 * @param receiveMicros when it was counted
 * @param ruleSetVersion the rule set whose counters the shards had to keep
 * @param shardTouches at least one, because the shard of the payer always hears of it
 */
public record OutcomeRecord(
        long sequence,
        long receiveMicros,
        long ruleSetVersion,
        PaymentOutcome outcome,
        List<ShardTouch> shardTouches,
        long handedOffNanos)
        implements JournalRecord {}
