package io.github.airajena.prahari.bench;

import io.github.airajena.prahari.bench.store.CounterStore;
import io.github.airajena.prahari.bench.store.LockStore;
import io.github.airajena.prahari.bench.store.MapStore;
import io.github.airajena.prahari.bench.store.RedisStore;
import io.github.airajena.prahari.bench.store.Shape;
import io.github.airajena.prahari.bench.store.ShardStore;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.MonotonicClock;
import io.github.airajena.prahari.core.shard.ShardGroup;
import io.github.airajena.prahari.sim.StandardRules;
import io.github.airajena.prahari.sim.loadgen.Answer;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.HdrHistogram.Histogram;

/** Only the counters of a decision, in one of several stores: no rules, no journal, no time limit. */
final class CounterTarget implements Target {

    private static final Answer DONE = new Answer(DecisionAction.ALLOW, List.of(), Answer.Source.RULES, 1, 1);

    private final CounterStore store;
    private final MonotonicClock clock = new MonotonicClock(0);
    private final JvmWatch jvm = new JvmWatch(false);

    CounterTarget(Options options) {
        Shape shape = new Shape(StandardRules.compile(1));
        int shards = options.number("shards", ShardGroup.defaultShardCount());
        String redis = options.text("redis", "redis://127.0.0.1:6379");
        String name = options.text("store");
        store = switch (name) {
            case "shards" -> new ShardStore(shape, shards, false);
            case "shards-by-user" -> new ShardStore(shape, shards, true);
            case "locks" -> new LockStore(shape);
            case "map" -> new MapStore(shape);
            case "redis" -> new RedisStore(shape, redis);
            default -> throw new IllegalArgumentException("unknown store: " + name);
        };
    }

    @Override
    public Answer answer(DecisionRequest request) {
        store.readAndAdd(request, clock.nowMicros());
        return DONE;
    }

    @Override
    public void startMeasuring() {
        jvm.startMeasuring();
    }

    @Override
    public Histogram inside() {
        return null;
    }

    @Override
    public Map<String, String> notes() throws Exception {
        Map<String, String> notes = jvm.notes(1);
        notes.remove("bytesPerRequest");
        if (store.shardsPerRequest() > 0) {
            notes.put("shardsPerRequest", String.format(Locale.ROOT, "%.2f", store.shardsPerRequest()));
        }
        return notes;
    }

    @Override
    public void close() {
        store.close();
        jvm.close();
    }
}
