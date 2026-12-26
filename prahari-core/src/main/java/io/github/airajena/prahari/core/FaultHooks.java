package io.github.airajena.prahari.core;

/**
 * Places where a test may slow down, stall or break the engine (08 D-13). Passed in at construction,
 * so production code has no test-only branches: it runs the same calls against {@link #NONE}.
 */
public interface FaultHooks {

    /** Does nothing. */
    FaultHooks NONE = new FaultHooks() {};

    /**
     * Runs on the request's thread before its message goes to a shard. Waiting here lets requests reach
     * shards in a different order than they arrived in.
     */
    default void beforeShardOffer(int shardId) {}

    /**
     * Runs on the shard thread before a message is applied. Blocking stalls the shard; a {@link
     * RuntimeException} fails that one message; an {@link Error} kills the shard.
     */
    default void beforeShardApply(int shardId) {}

    /** Runs on the journal thread before it takes the next record. Blocking stalls the journal. */
    default void beforeJournalTake() {}
}
