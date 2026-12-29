package io.github.airajena.prahari.bench;

import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.sim.loadgen.Answer;
import io.github.airajena.prahari.sim.loadgen.PrahariClient;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import org.HdrHistogram.Histogram;

/** A running Prahari server in another process, asked as a payment service would (09 §3.1). */
final class GrpcTarget implements Target {

    private final PrahariClient prahari;
    private final JvmWatch jvm = new JvmWatch(false);
    private Histogram before = new Histogram(3);

    GrpcTarget(Options options) throws IOException, InterruptedException {
        prahari = new PrahariClient(options.text("target", "127.0.0.1:9090"));
        prahari.requireServing(Duration.ofSeconds(30));
        PrahariClient.warmUp();
    }

    @Override
    public Answer answer(DecisionRequest request) {
        return prahari.apply(request);
    }

    @Override
    public void startMeasuring() {
        before = prahari.serverLatency().copy();
        jvm.startMeasuring();
    }

    @Override
    public Histogram inside() {
        Histogram inside = prahari.serverLatency().copy();
        inside.subtract(before);
        return inside;
    }

    @Override
    public Map<String, String> notes() throws InterruptedException {
        // Of this client. The server has its own metrics.
        return Map.of("machineCores", jvm.notes(1).get("machineCores"));
    }

    @Override
    public void close() {
        prahari.close();
        jvm.close();
    }
}
