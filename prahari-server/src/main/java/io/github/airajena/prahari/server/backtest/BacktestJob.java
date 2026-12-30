package io.github.airajena.prahari.server.backtest;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.backtest.BacktestResult;
import io.github.airajena.prahari.core.rule.Rollout;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleMode;
import java.time.Instant;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One back-test, from the request to the end.
 *
 * @param replayMode how it was done, once it has succeeded
 */
record BacktestJob(
        long id,
        Status status,
        Instant from,
        Instant to,
        List<Candidate> rules,
        boolean onlyRecordedFacts,
        String labelsFile,
        int progressPercent,
        long recordsRead,
        BacktestResult.Mode replayMode,
        String failure,
        String requestedBy,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt) {

    enum Status {
        QUEUED,
        RUNNING,
        SUCCEEDED,
        FAILED,
        CANCELLED
    }

    /**
     * A copy of a rule to test.
     *
     * @param version {@code null} for a rule that is not saved anywhere
     */
    record Candidate(
            String ruleId,
            Integer version,
            Checkpoint checkpoint,
            String condition,
            RuleAction action,
            String segment) {

        RuleDefinition definition() {
            return new RuleDefinition(
                    ruleId,
                    checkpoint,
                    condition,
                    action,
                    RuleMode.DRAFT,
                    "A candidate of a back-test.",
                    new Rollout(100, segment));
        }

        String name() {
            return version == null ? ruleId : ruleId + " v" + version;
        }
    }

    private static final Pattern NAME = Pattern.compile("bt_(\\d{1,18})");

    /** The ID that callers see, such as {@code bt_000042}. */
    String name() {
        return "bt_%06d".formatted(id);
    }

    /** Returns -1, which no job has, if this is not a job ID. */
    static long idOf(String name) {
        Matcher matcher = NAME.matcher(name);
        return matcher.matches() ? Long.parseLong(matcher.group(1)) : -1;
    }
}
