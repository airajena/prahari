package io.github.airajena.prahari.core.journal;

import io.github.airajena.prahari.core.decision.ShardTouch;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.util.List;

/** A record of the journal. Every record tells about something that changed counters. */
public sealed interface JournaledEvent permits JournaledDecision, JournaledOutcome, JournaledMerge, JournaledBackfill {

    /** Decisions and all other events share one row of numbers. */
    long sequence();

    long receiveMicros();

    /** The rule set whose counters the shards had to keep. */
    long ruleSetVersion();

    List<ShardTouch> shardTouches();

    /** Makes {@code message} what a shard was sent, except for the keys. {@code touch} is one of {@link #shardTouches}. */
    void repeatIn(ShardRequest message, ShardTouch touch);

    /** {@code true} if a shard died before it could say where this event sits in its order. */
    default boolean hasUnknownShardSeq() {
        return shardTouches().stream().anyMatch(t -> t.shardSeq() == ShardTouch.UNKNOWN_SEQ);
    }
}
