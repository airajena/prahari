package io.github.airajena.prahari.server.web;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes one JSON line for every admin action that changes something, whether it worked or not
 * (12 §6.4). Never holds a key or the text of a condition.
 */
@Component
public final class AuditLog {

    private static final Logger LOG = LoggerFactory.getLogger("prahari.audit");

    /** What a successful action did. */
    public record Entry(String target, Map<String, Object> details) {}

    private final JsonMapper json;

    AuditLog(JsonMapper json) {
        this.json = json;
    }

    /** Runs an action and logs it. {@code target} is used if the action fails. */
    public <T> T run(Caller caller, String action, String target, Supplier<T> change, Function<T, Entry> done) {
        T result;
        try {
            result = change.get();
        } catch (ApiException e) {
            write(
                    caller,
                    action,
                    new Entry(target, Map.of()),
                    "rejected",
                    e.code().name());
            throw e;
        } catch (RuntimeException e) {
            write(
                    caller,
                    action,
                    new Entry(target, Map.of()),
                    "failed",
                    e.getClass().getSimpleName());
            throw e;
        }
        write(caller, action, done.apply(result), "success", null);
        return result;
    }

    private void write(Caller caller, String action, Entry entry, String result, String reason) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "audit");
        line.put("ts", Instant.now().toString());
        line.put("actor", caller.name());
        line.put("action", action);
        line.put("target", entry.target());
        line.put("details", entry.details());
        line.put("result", result);
        if (reason != null) {
            line.put("reason", reason);
        }
        line.put("sourceIp", caller.sourceIp());
        LOG.info(json.writeValueAsString(line));
    }
}
