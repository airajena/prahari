package io.github.airajena.prahari.core.replay;

/** Snapshots do not fit the journal, so the counters must be rebuilt in another way. */
final class SnapshotRejected extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** Stands for a reason that has nothing to do with one shard's snapshot. */
    static final int ALL_SHARDS = -1;

    private final int shardId;

    SnapshotRejected(int shardId, String why) {
        super(why, null, false, false);
        this.shardId = shardId;
    }

    int shardId() {
        return shardId;
    }
}
