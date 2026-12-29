package io.github.airajena.prahari.bench.store;

import io.github.airajena.prahari.core.decision.DecisionRequest;

/**
 * One way to keep the counters, for comparing shards with the alternatives (09 §4, Experiments 1, 2, 8).
 *
 * <p>Every store does the same work for a request: find all of its keys, read their counters as they were
 * before the request, then add it. Any thread may call it.
 */
public interface CounterStore extends AutoCloseable {

    /**
     * @param micros receive time, epoch microseconds
     * @return one value per counter in the order of {@link Shape}; 0 for keys that this checkpoint does not use
     */
    long[] readAndAdd(DecisionRequest request, long micros);

    /** Shards that one request had to ask, on average, or 0 if there are none. */
    default double shardsPerRequest() {
        return 0;
    }

    @Override
    void close();
}
