package io.github.airajena.prahari.bench.store;

import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.shard.LockingCounterStore;
import io.github.airajena.prahari.core.shard.ShardRequest;

/** The same tables as Prahari, but each part is guarded by a lock and the caller does the work itself. */
public final class LockStore implements CounterStore {

    /** As in 09 §4, Experiment 2. */
    private static final int STRIPES = 16;

    private final Shape shape;
    private final LockingCounterStore store;

    public LockStore(Shape shape) {
        this.shape = shape;
        this.store = new LockingCounterStore(STRIPES, shape.layout());
    }

    @Override
    public long[] readAndAdd(DecisionRequest request, long micros) {
        long[] out = new long[shape.size()];
        long userHash = request.keyHash(EntityType.USER);
        // One lock at a time, so two requests can never wait for each other.
        for (EntityType entity : shape.entities(request.checkpoint())) {
            long keyHash = entity == EntityType.USER ? userHash : request.keyHash(entity);
            ShardRequest message = new ShardRequest(1, shape.layout())
                    .event(micros, request.checkpoint(), request.amountPaise(), userHash)
                    .addKey(entity, keyHash);
            store.apply(store.stripeOf(keyHash), message);
            for (int s = 0; s < shape.specs(entity).length; s++) {
                out[shape.offset(entity) + s] = message.value(0, s);
            }
        }
        return out;
    }

    @Override
    public void close() {
        // nothing runs
    }
}
