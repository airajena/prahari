package io.github.airajena.prahari.server.web;

import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.stereotype.Component;

/**
 * Writes one line for every admin action that changes something, whether it worked or not
 * (12 §6.4). Never holds a key or the text of a condition.
 */
@Component
public final class AuditLog {

    private static final Logger LOG = LoggerFactory.getLogger("prahari.audit");

    /** What a successful action did. */
    public record Entry(String target, Map<String, Object> details) {}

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
        LoggingEventBuilder line = LOG.atInfo()
                .addKeyValue("actor", caller.name())
                .addKeyValue("action", action)
                .addKeyValue("target", entry.target())
                .addKeyValue("details", entry.details())
                .addKeyValue("result", result);
        if (reason != null) {
            line = line.addKeyValue("reason", reason);
        }
        line.addKeyValue("sourceIp", caller.sourceIp())
                .log("audit: {} of {} by {}: {}", action, entry.target(), caller.name(), result);
    }
}
