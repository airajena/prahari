package io.github.airajena.prahari.core.decision;

import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.util.ArrayList;
import java.util.List;

/**
 * "In this shard, as its event number {@code shardSeq}, these keys were read and updated." Recompute
 * needs exactly this to repeat what the shard did (FR-41).
 *
 * @param shardSeq {@link #UNKNOWN_SEQ} only if the shard thread died before replying
 */
public record ShardTouch(int shardId, long shardSeq, List<Key> keys) {

    public static final long UNKNOWN_SEQ = -1;

    public ShardTouch {
        keys = List.copyOf(keys);
    }

    public record Key(EntityType entity, long keyHash) {}

    /** What the shards did with the first {@code count} messages. All of them must be answered. */
    static List<ShardTouch> of(ShardRequest[] messages, int count) {
        List<ShardTouch> touches = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            ShardRequest message = messages[i];
            if (message.reply() == ShardRequest.Reply.ERROR) {
                continue; // refused before any counter changed
            }
            List<Key> keys = new ArrayList<>(message.keyCount());
            for (int k = 0; k < message.keyCount(); k++) {
                keys.add(new Key(message.entity(k), message.keyHash(k)));
            }
            boolean known = message.reply() == ShardRequest.Reply.OK;
            touches.add(new ShardTouch(message.shardId(), known ? message.shardSeq() : UNKNOWN_SEQ, keys));
        }
        return touches;
    }
}
