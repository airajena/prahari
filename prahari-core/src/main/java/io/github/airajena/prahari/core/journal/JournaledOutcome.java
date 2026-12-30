package io.github.airajena.prahari.core.journal;

import io.github.airajena.prahari.core.decision.OutcomeRecord;
import io.github.airajena.prahari.core.decision.PaymentOutcome;
import io.github.airajena.prahari.core.decision.ShardTouch;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.util.List;

/** What became of a payment was counted. See {@link OutcomeRecord}. */
public record JournaledOutcome(
        long sequence, long receiveMicros, long ruleSetVersion, PaymentOutcome outcome, List<ShardTouch> shardTouches)
        implements JournaledEvent {

    public JournaledOutcome {
        shardTouches = List.copyOf(shardTouches);
    }

    static JournaledOutcome of(OutcomeRecord r) {
        return new JournaledOutcome(r.sequence(), r.receiveMicros(), r.ruleSetVersion(), r.outcome(), r.shardTouches());
    }

    @Override
    public void repeatIn(ShardRequest message, ShardTouch touch) {
        message.outcome(
                outcome.eventMicros(), outcome.type(), outcome.amountPaise(), outcome.partition(), outcome.offset());
    }
}
