package io.github.airajena.prahari.server.backtest;

import io.github.airajena.prahari.core.counter.CounterSpec;
import java.time.Instant;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Filling the new counters of a rule, from the request to the end. */
record BackfillJob(
        long id,
        String ruleId,
        List<CounterSpec> counters,
        Status status,
        long recordsRead,
        long keysFilled,
        String failure,
        String requestedBy,
        Instant startedAt,
        Instant finishedAt) {

    enum Status {
        QUEUED,
        RUNNING,
        SUCCEEDED,
        FAILED
    }

    private static final Pattern NAME = Pattern.compile("bf_(\\d{1,18})");

    /** The ID that callers see, such as {@code bf_000007}. */
    String name() {
        return "bf_%06d".formatted(id);
    }

    /** Returns -1, which no job has, if this is not a job ID. */
    static long idOf(String name) {
        Matcher matcher = NAME.matcher(name);
        return matcher.matches() ? Long.parseLong(matcher.group(1)) : -1;
    }
}
