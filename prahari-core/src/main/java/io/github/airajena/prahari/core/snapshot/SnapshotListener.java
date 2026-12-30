package io.github.airajena.prahari.core.snapshot;

/** Hears what the snapshot writer does, for metrics and logs. Called on its thread. */
public interface SnapshotListener {

    SnapshotListener NONE = new SnapshotListener() {};

    /**
     * A snapshot is safely on disk.
     *
     * @param copyNanos how long the shard was busy copying in total
     * @param longestHoldNanos the longest that copying held up one message
     * @param tookNanos from asking the shard until the file was on disk
     */
    default void taken(SnapshotHeader header, long bytes, long copyNanos, long longestHoldNanos, long tookNanos) {}

    /** A snapshot could not be written. The shard's earlier ones are still there. */
    default void failed(int shardId, Exception error) {}
}
