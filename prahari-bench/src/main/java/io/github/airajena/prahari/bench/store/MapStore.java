package io.github.airajena.prahari.bench.store;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.Window;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What most Java programmers would write first: a {@link ConcurrentHashMap} with one object per key, changed
 * inside {@code compute}, which locks only that key's part of the map.
 *
 * <p>There is no order of events across keys here, so past decisions cannot be computed again exactly. Idle
 * keys are never removed, which a real version would have to do.
 */
public final class MapStore implements CounterStore {

    private record Key(EntityType entity, long hash) {}

    private final Shape shape;
    private final Map<Key, KeyCounters> counters = new ConcurrentHashMap<>();

    public MapStore(Shape shape) {
        this.shape = shape;
    }

    @Override
    public long[] readAndAdd(DecisionRequest request, long micros) {
        long[] out = new long[shape.size()];
        long userHash = request.keyHash(EntityType.USER);
        for (EntityType entity : shape.entities(request.checkpoint())) {
            long keyHash = entity == EntityType.USER ? userHash : request.keyHash(entity);
            CounterSpec[] specs = shape.specs(entity);
            counters.compute(new Key(entity, keyHash), (_, old) -> {
                KeyCounters mine = old == null ? new KeyCounters(specs.length) : old;
                for (int s = 0; s < specs.length; s++) {
                    out[shape.offset(entity) + s] =
                            mine.readAndAdd(s, specs[s], request.checkpoint(), micros, request.amountPaise(), userHash);
                }
                return mine;
            });
        }
        return out;
    }

    /** The counters of one key. Only used inside {@code compute}. */
    private static final class KeyCounters {

        private final long[][] rings;
        private final long[] heads;
        /** Per distinct counter: each payer and the newest bucket with a payment of theirs. */
        private final Map<Integer, Map<Long, Long>> payers = new HashMap<>();

        KeyCounters(int specs) {
            rings = new long[specs][Window.BUCKETS];
            heads = new long[specs];
        }

        long readAndAdd(int s, CounterSpec spec, Checkpoint checkpoint, long micros, long amountPaise, long payer) {
            long bucket = spec.window().bucketOf(micros);
            boolean adds = spec.event() == checkpoint.eventType();
            if (spec.kind() == CounterKind.DISTINCT) {
                Map<Long, Long> last = payers.computeIfAbsent(s, _ -> new HashMap<>());
                if (bucket > heads[s]) {
                    last.values().removeIf(b -> b <= bucket - Window.BUCKETS);
                    heads[s] = bucket;
                }
                long count = last.size();
                if (adds) {
                    last.merge(payer, bucket, Math::max);
                }
                return count;
            }
            long[] ring = rings[s];
            for (long b = Math.max(heads[s] + 1, bucket - Window.BUCKETS + 1); b <= bucket; b++) {
                ring[Math.floorMod(b, Window.BUCKETS)] = 0;
            }
            heads[s] = Math.max(heads[s], bucket);
            long sum = 0;
            for (long value : ring) {
                sum += value;
            }
            if (adds && bucket > heads[s] - Window.BUCKETS) {
                ring[Math.floorMod(bucket, Window.BUCKETS)] += spec.kind() == CounterKind.SUM ? amountPaise : 1;
            }
            return sum;
        }
    }

    @Override
    public void close() {
        // nothing runs
    }
}
