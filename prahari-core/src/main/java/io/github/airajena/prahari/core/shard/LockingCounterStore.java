package io.github.airajena.prahari.core.shard;

import io.github.airajena.prahari.core.counter.KeyHashing;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The "why not just use locks?" alternative to shards, kept for the M12 benchmark.
 *
 * <p>Same counters, same routing, but no owner threads: each caller applies its own request while
 * holding the stripe's lock. Simpler, and correct, but callers on a hot stripe queue up on the lock
 * and that wait shows up as tail latency.
 */
public final class LockingCounterStore {

    private final ShardState[] stripes;
    private final ReentrantLock[] locks;

    public LockingCounterStore(int stripeCount, CounterLayout layout) {
        if (stripeCount < 1) {
            throw new IllegalArgumentException("stripeCount must be positive");
        }
        this.stripes = new ShardState[stripeCount];
        this.locks = new ReentrantLock[stripeCount];
        for (int i = 0; i < stripeCount; i++) {
            stripes[i] = new ShardState(layout, Shard.DEFAULT_INITIAL_KEYS);
            locks[i] = new ReentrantLock();
        }
    }

    public int stripeOf(long keyHash) {
        return KeyHashing.shardOf(keyHash, stripes.length);
    }

    /**
     * Reads and adds every key of the request on the calling thread, under the stripe's lock, then
     * marks it done. All keys must route to {@code stripe}.
     */
    public void apply(int stripe, ShardRequest request) {
        ShardState state = stripes[stripe];
        state.checkFits(request);
        long seq;
        ReentrantLock lock = locks[stripe];
        lock.lock();
        try {
            seq = state.apply(request);
            state.afterMessage();
        } finally {
            lock.unlock();
        }
        request.complete(stripe, seq);
    }

    public int size() {
        return stripes.length;
    }
}
