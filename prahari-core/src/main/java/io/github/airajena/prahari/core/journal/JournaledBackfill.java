package io.github.airajena.prahari.core.journal;

import io.github.airajena.prahari.core.counter.KeyHistory;
import io.github.airajena.prahari.core.decision.BackfillRecord;
import io.github.airajena.prahari.core.decision.ShardTouch;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.util.List;

/**
 * A counter was told what it had not counted before it was kept. The record has the values themselves, so a
 * replay needs nothing older than it.
 */
public record JournaledBackfill(
        long sequence, long receiveMicros, long ruleSetVersion, KeyHistory missed, List<ShardTouch> shardTouches)
        implements JournaledEvent {

    public JournaledBackfill {
        shardTouches = List.copyOf(shardTouches);
    }

    static JournaledBackfill of(BackfillRecord r) {
        return new JournaledBackfill(
                r.sequence(), r.receiveMicros(), r.ruleSetVersion(), r.missed(), List.of(r.shardTouch()));
    }

    @Override
    public void repeatIn(ShardRequest message, ShardTouch touch) {
        message.history(missed);
    }
}
