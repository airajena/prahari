package io.github.airajena.prahari.server;

import ch.qos.logback.classic.pattern.ThrowableProxyConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import java.time.Instant;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.event.KeyValuePair;
import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.JsonWriterStructuredLogFormatter;

/**
 * Writes each log line as one JSON object (11 §4.1). Spring finds it by its name in {@code application.yml}.
 *
 * <p>Prahari's own messages look like {@code event_name: some text}. Here they become the two fields
 * {@code event} and {@code msg}. Messages of libraries have no event.
 */
public final class JsonLogFormat extends JsonWriterStructuredLogFormatter<ILoggingEvent> {

    private static final Pattern EVENT = Pattern.compile("([a-z][a-z0-9_]*)(?:: (.*))?", Pattern.DOTALL);

    JsonLogFormat(ThrowableProxyConverter stackTraces) {
        super(line -> members(line, stackTraces), null);
    }

    private static void members(JsonWriter.Members<ILoggingEvent> line, ThrowableProxyConverter stackTraces) {
        line.add("ts", e -> Instant.ofEpochMilli(e.getTimeStamp()).toString());
        line.add("level", e -> e.getLevel().toString());
        line.add("logger", ILoggingEvent::getLoggerName);
        line.add("thread", ILoggingEvent::getThreadName);
        line.add("event", JsonLogFormat::event).whenNotNull();
        line.add("msg", JsonLogFormat::text);
        line.add("traceId", e -> e.getMDCPropertyMap().get("traceId")).whenNotNull();
        line.from(JsonLogFormat::details)
                .usingExtractedPairs(Iterable::forEach, (KeyValuePair pair) -> pair.key, pair -> pair.value);
        line.add("stackTrace", e -> e.getThrowableProxy() == null ? null : stackTraces.convert(e))
                .whenNotNull();
    }

    private static List<KeyValuePair> details(ILoggingEvent e) {
        return e.getKeyValuePairs() == null ? List.of() : e.getKeyValuePairs();
    }

    private static Matcher parts(ILoggingEvent e) {
        Matcher parts = EVENT.matcher(e.getFormattedMessage());
        return e.getLoggerName().contains("prahari") && parts.matches() ? parts : null;
    }

    private static String event(ILoggingEvent e) {
        Matcher parts = parts(e);
        return parts == null ? null : parts.group(1);
    }

    private static String text(ILoggingEvent e) {
        Matcher parts = parts(e);
        return parts == null || parts.group(2) == null ? e.getFormattedMessage() : parts.group(2);
    }
}
