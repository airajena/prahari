package io.github.airajena.prahari.server.rules;

import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.Window;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Knows which counters show too little, because the shards have not kept them for a whole window and no backfill
 * has filled them since (FR-37).
 */
@Component
public class ColdCounters {

    /** A counter as {@code backfill_jobs} has it. */
    private record Stored(EntityType entity, CounterKind kind, Window window, EventType event) {}

    private final Publisher publisher;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    ColdCounters(Publisher publisher, JdbcClient jdbc, JsonMapper json) {
        this.publisher = publisher;
        this.jdbc = jdbc;
        this.json = json;
    }

    /** A counter that is not kept at all is cold, too. */
    public List<CounterSpec> among(Collection<CounterSpec> counters) {
        return counters.stream().filter(this::isCold).toList();
    }

    private boolean isCold(CounterSpec counter) {
        Instant since = publisher.keptSince(counter);
        if (since == null) {
            return true;
        }
        return since.plus(counter.window().lengthMicros(), ChronoUnit.MICROS).isAfter(Instant.now())
                && !wasFilled(counter, since);
    }

    private boolean wasFilled(CounterSpec counter, Instant since) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM backfill_jobs"
                        + " WHERE status = 'SUCCEEDED' AND finished_at > ? AND counters @> ?::jsonb)")
                .params(since.atOffset(ZoneOffset.UTC), write(List.of(counter)))
                .query(Boolean.class)
                .single();
    }

    /** As JSON for {@code backfill_jobs.counters}. */
    public String write(List<CounterSpec> counters) {
        return json.writeValueAsString(counters.stream()
                .map(c -> new Stored(c.entity(), c.kind(), c.window(), c.event()))
                .toList());
    }

    public List<CounterSpec> read(String counters) {
        return List.of(json.readValue(counters, Stored[].class)).stream()
                .map(c -> new CounterSpec(c.entity(), c.kind(), c.window(), c.event()))
                .toList();
    }
}
