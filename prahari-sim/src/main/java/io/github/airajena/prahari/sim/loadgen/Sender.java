package io.github.airajena.prahari.sim.loadgen;

import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;

/** Delivers planned requests to an engine. It never sees a label. Used by one thread. */
public interface Sender extends AutoCloseable {

    /**
     * Sends the next request when it is due.
     *
     * @param offsetMicros when that is, counted from the start of the run; never less than the time before
     * @return the answer, perhaps not there yet
     */
    CompletableFuture<Decision> send(long offsetMicros, DecisionRequest request);

    /** Waits for all answers. */
    @Override
    void close() throws IOException;
}
