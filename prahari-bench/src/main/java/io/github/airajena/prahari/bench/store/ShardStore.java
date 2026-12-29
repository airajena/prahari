package io.github.airajena.prahari.bench.store;

import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.shard.ShardGroup;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * Prahari's own way: each key belongs to one shard, and only that shard's thread touches it.
 *
 * <p>With {@code byUser}, a user's pairs live on the user's shard (Experiment 8), so a request has fewer
 * shards to ask.
 */
public final class ShardStore implements CounterStore {

    private static final long LONGEST_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final Shape shape;
    private final boolean byUser;
    private final ShardGroup shards;
    private final LongAdder requests = new LongAdder();
    private final LongAdder messages = new LongAdder();

    public ShardStore(Shape shape, int shardCount, boolean byUser) {
        this.shape = shape;
        this.byUser = byUser;
        shards = new ShardGroup(shardCount, shape.layout(), QueueType.DEFAULT, 4_096);
        shards.start();
    }

    @Override
    public long[] readAndAdd(DecisionRequest request, long micros) {
        EntityType[] entities = shape.entities(request.checkpoint());
        ShardRequest[] sent = new ShardRequest[entities.length];
        int[] sentTo = new int[entities.length];
        int count = 0;
        long userHash = request.keyHash(EntityType.USER);
        for (EntityType entity : entities) {
            long keyHash = entity == EntityType.USER ? userHash : request.keyHash(entity);
            int shard = shards.shardOf(byUser && entity == EntityType.PAIR ? userHash : keyHash);
            int at = 0;
            while (at < count && sentTo[at] != shard) {
                at++;
            }
            if (at == count) {
                sentTo[at] = shard;
                sent[at] = new ShardRequest(1, shape.layout())
                        .event(micros, request.checkpoint(), request.amountPaise(), userHash);
                count++;
            }
            sent[at].addKey(entity, keyHash);
        }
        for (int i = 0; i < count; i++) {
            if (!shards.shard(sentTo[i]).offer(sent[i])) {
                throw new IllegalStateException("queue of shard " + sentTo[i] + " is full");
            }
        }
        requests.increment();
        messages.add(count);
        long[] out = new long[shape.size()];
        long deadline = System.nanoTime() + LONGEST_WAIT_NANOS;
        for (int i = 0; i < count; i++) {
            if (!sent[i].await(deadline)) {
                throw new IllegalStateException("shard " + sentTo[i] + " does not answer");
            }
            copy(sent[i], out);
        }
        return out;
    }

    private void copy(ShardRequest reply, long[] out) {
        for (int k = 0; k < reply.keyCount(); k++) {
            EntityType entity = reply.entity(k);
            for (int s = 0; s < shape.specs(entity).length; s++) {
                out[shape.offset(entity) + s] = reply.value(k, s);
            }
        }
    }

    @Override
    public double shardsPerRequest() {
        return (double) messages.sum() / Math.max(1, requests.sum());
    }

    @Override
    public void close() {
        shards.close();
    }
}
