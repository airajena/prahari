package io.github.airajena.prahari.core.journal;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.decision.PayeeMergeRecord;
import io.github.airajena.prahari.core.decision.ShardTouch;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.util.List;

/** One part of a split payee was told what the others have counted. See {@link PayeeMergeRecord}. */
public record JournaledMerge(
        long sequence,
        long receiveMicros,
        long ruleSetVersion,
        long eventMicros,
        Checkpoint checkpoint,
        long count,
        long amountPaise,
        List<ShardTouch> shardTouches)
        implements JournaledEvent {

    public JournaledMerge {
        shardTouches = List.copyOf(shardTouches);
    }

    static JournaledMerge of(PayeeMergeRecord r) {
        return new JournaledMerge(
                r.sequence(),
                r.receiveMicros(),
                r.ruleSetVersion(),
                r.eventMicros(),
                r.checkpoint(),
                r.count(),
                r.amountPaise(),
                List.of(r.shardTouch()));
    }

    @Override
    public void repeatIn(ShardRequest message, ShardTouch touch) {
        message.events(eventMicros, checkpoint, count, amountPaise);
    }
}
