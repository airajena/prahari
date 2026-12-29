package io.github.airajena.prahari.bench;

import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.sim.loadgen.Answer;
import java.io.IOException;
import java.util.Map;
import org.HdrHistogram.Histogram;

/** What gets the load. */
interface Target extends AutoCloseable {

    /** Called on one virtual thread per request. */
    Answer answer(DecisionRequest request);

    /** The warm-up is over: count from here. */
    void startMeasuring();

    /** Nanoseconds spent in the target itself since {@link #startMeasuring}, or {@code null}. */
    Histogram inside();

    /** Other numbers worth keeping. Called once, before {@link #close}. */
    Map<String, String> notes() throws Exception;

    @Override
    void close() throws IOException;
}
