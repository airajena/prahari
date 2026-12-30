package io.github.airajena.prahari.bench.store;

import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.CounterTable;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.lettuce.core.RedisClient;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/**
 * The counters in Redis, which is how it is usually done when several servers share them (09 D-3).
 *
 * <p>One script per key reads all of its counters and adds the event as one step. The scripts of a request are
 * sent together, so it waits for one round trip. All requests share one connection, which sends whatever is
 * waiting at once. All counts and sums of a key are one packed value, so a script reads and writes it once.
 * Payers are a sorted set by the newest bucket they paid in, which Redis can count without going through it.
 */
public final class RedisStore implements CounterStore {

    private static final String SCRIPT = """
            -- KEYS[1]: all counts and sums of this key, packed: per counter its newest bucket and 12 buckets
            -- ARGV: amount, payer, expiry in seconds, then per counter: kind, adds, bucket now
            local packed = redis.call('GET', KEYS[1])
            local numbers = packed and {struct.unpack(string.rep('d', (#packed / 8)), packed)} or {}
            local out, at, changed = {}, 0, false
            for i = 4, #ARGV, 3 do
              local kind, adds, bucket = ARGV[i], ARGV[i + 1] == '1', tonumber(ARGV[i + 2])
              if kind == 'DISTINCT' then
                local name = KEYS[1] .. ':' .. i
                redis.call('ZREMRANGEBYSCORE', name, '-inf', bucket - 12)
                out[#out + 1] = redis.call('ZCARD', name)
                if adds then
                  redis.call('ZADD', name, 'GT', bucket, ARGV[2])
                  redis.call('EXPIRE', name, ARGV[3])
                end
              else
                local head = numbers[at + 1] or bucket
                for b = math.max(head, bucket - 12) + 1, bucket do
                  numbers[at + 2 + b % 12] = 0
                end
                numbers[at + 1] = math.max(head, bucket)
                local sum = 0
                for p = at + 2, at + 13 do
                  numbers[p] = numbers[p] or 0
                  sum = sum + numbers[p]
                end
                out[#out + 1] = sum
                if adds and bucket > head - 12 then
                  local p = at + 2 + bucket % 12
                  numbers[p] = numbers[p] + (kind == 'SUM' and tonumber(ARGV[1]) or 1)
                  changed = true
                end
                at = at + 13
              end
            end
            if changed then
              redis.call('SET', KEYS[1], struct.pack(string.rep('d', at), unpack(numbers)), 'EX', ARGV[3])
            end
            return out
            """;

    /** The longest window and one bucket more. */
    private static final String EXPIRY_SECONDS =
            Long.toString(TimeUnit.MICROSECONDS.toSeconds(CounterTable.EVICT_AFTER_MICROS));

    private final Shape shape;
    private final RedisClient client;
    private final StatefulRedisConnection<String, String> connection;
    private final String script;

    /** @param uri such as {@code redis://127.0.0.1:6379}. Everything in that database is deleted */
    public RedisStore(Shape shape, String uri) {
        this.shape = shape;
        client = RedisClient.create(uri);
        connection = client.connect();
        connection.sync().flushdb();
        script = connection.sync().scriptLoad(SCRIPT);
    }

    @Override
    public long[] readAndAdd(DecisionRequest request, long micros) {
        EntityType[] entities = shape.entities(request.checkpoint());
        String payer = Long.toHexString(request.keyHash(EntityType.USER));
        List<CompletionStage<List<Long>>> answers = new ArrayList<>(entities.length);
        for (EntityType entity : entities) {
            CounterSpec[] specs = shape.specs(entity);
            String[] arguments = new String[3 + 3 * specs.length];
            arguments[0] = Long.toString(request.amountPaise());
            arguments[1] = payer;
            arguments[2] = EXPIRY_SECONDS;
            for (int s = 0; s < specs.length; s++) {
                int at = 3 + 3 * s;
                arguments[at] = specs[s].kind().name();
                arguments[at + 1] = specs[s].event() == request.checkpoint().eventType() ? "1" : "0";
                arguments[at + 2] = Long.toString(specs[s].window().bucketOf(micros));
            }
            String key = entity.name() + ":" + Long.toHexString(request.keyHash(entity));
            answers.add(connection.async().evalsha(script, ScriptOutputType.MULTI, new String[] {key}, arguments));
        }
        long[] out = new long[shape.size()];
        for (int e = 0; e < entities.length; e++) {
            List<Long> values = answers.get(e).toCompletableFuture().join();
            for (int s = 0; s < values.size(); s++) {
                out[shape.offset(entities[e]) + s] = values.get(s);
            }
        }
        return out;
    }

    @Override
    public void close() {
        connection.close();
        client.shutdown();
    }
}
