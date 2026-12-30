package io.github.airajena.prahari.server.backtest;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.backtest.Backtest;
import io.github.airajena.prahari.core.backtest.BacktestResult;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleSetException;
import io.github.airajena.prahari.server.EngineHost;
import io.github.airajena.prahari.server.backtest.BacktestController.InlineRule;
import io.github.airajena.prahari.server.backtest.BacktestController.RuleRequest;
import io.github.airajena.prahari.server.backtest.BacktestController.StartRequest;
import io.github.airajena.prahari.server.backtest.BacktestJob.Candidate;
import io.github.airajena.prahari.server.backtest.BacktestJob.Status;
import io.github.airajena.prahari.server.rules.RuleService;
import io.github.airajena.prahari.server.web.ApiException;
import io.github.airajena.prahari.server.web.Checks;
import io.github.airajena.prahari.server.web.ErrorCode;
import io.github.airajena.prahari.server.web.ErrorDetail;
import io.github.airajena.prahari.server.web.Page;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Checks back-test requests and answers questions about jobs (05 §3.7). {@link BacktestWorker} does the work. */
@Service
class BacktestService {

    private static final String AUTO = "AUTO";
    private static final String FACTS = "FACTS";

    private final BacktestStore store;
    private final BacktestWorker worker;
    private final RuleService rules;
    private final EngineHost host;
    private final Path labelsDir;

    BacktestService(
            BacktestStore store,
            BacktestWorker worker,
            RuleService rules,
            EngineHost host,
            @Value("${prahari.labels-dir}") Path labelsDir) {
        this.store = store;
        this.worker = worker;
        this.rules = rules;
        this.host = host;
        this.labelsDir = labelsDir;
    }

    BacktestStore.Queued start(StartRequest request, String by) {
        checkRequest(request);
        List<Candidate> candidates = new ArrayList<>();
        for (RuleRequest rule : request.rules()) {
            candidates.add(rule.inline() == null ? saved(rule) : inline(rule.inline()));
        }
        try {
            Backtest.candidates(candidates.stream().map(Candidate::definition).toList());
        } catch (RuleSetException e) {
            throw new ApiException(
                    ErrorCode.RULE_COMPILE_FAILED,
                    "These rules cannot be tested together.",
                    e.problems().stream().map(ErrorDetail::general).toList());
        }
        if (request.labelsFile() != null && !LabelFiles.exists(labelsDir, request.labelsFile())) {
            throw new ApiException(ErrorCode.NOT_FOUND, "There is no labels file " + request.labelsFile() + ".");
        }
        BacktestStore.Queued queued = store.add(
                        request.from().truncatedTo(ChronoUnit.MICROS),
                        request.to().truncatedTo(ChronoUnit.MICROS),
                        candidates,
                        FACTS.equals(request.replayMode()),
                        request.labelsFile(),
                        by)
                .orElseThrow(() -> new ApiException(
                        ErrorCode.JOB_QUEUE_FULL, "Too many back-tests are waiting. Cancel one, or try again later."));
        worker.wake();
        return queued;
    }

    private void checkRequest(StartRequest request) {
        host.engine(); // until recovery is done there is no journal to test on
        Checks checks = new Checks()
                .require(request.from() != null, "from", "is required")
                .require(request.to() != null, "to", "is required");
        if (request.from() != null && request.to() != null) {
            Instant now = Instant.now();
            Duration kept = host.journalRetention();
            checks.require(!request.to().isAfter(now), "to", "must not be in the future")
                    .require(request.from().isBefore(request.to()), "from", "must be before to")
                    .require(
                            !request.from().isBefore(now.minus(kept)),
                            "from",
                            "is too long ago: the journal is kept for " + kept.toDays() + " days");
        }
        List<RuleRequest> asked = request.rules();
        boolean goodSize = asked != null && !asked.isEmpty() && asked.size() <= Backtest.MAX_RULES;
        checks.require(goodSize, "rules", "must have 1 to " + Backtest.MAX_RULES + " entries");
        for (int i = 0; goodSize && i < asked.size(); i++) {
            RuleRequest rule = asked.get(i);
            checks.require(
                    rule != null
                            && (rule.ruleId() == null) != (rule.inline() == null)
                            && (rule.version() == null || rule.ruleId() != null),
                    "rules[" + i + "]",
                    "must have either ruleId, with or without version, or inline");
        }
        String mode = request.replayMode();
        checks.require(
                        mode == null || mode.equals(AUTO) || mode.equals(FACTS),
                        "replayMode",
                        "must be " + AUTO + " or " + FACTS)
                .require(
                        request.labelsFile() == null || LabelFiles.isPlainName(request.labelsFile()),
                        "labelsFile",
                        "must be the plain name of a .csv file, without a folder")
                .done();
    }

    private Candidate saved(RuleRequest asked) {
        RuleService.Saved found = rules.saved(asked.ruleId(), asked.version());
        rules.compile(found.rule()); // an old rule may not compile any more
        return new Candidate(
                found.rule().id(),
                found.version(),
                found.rule().checkpoint(),
                found.rule().condition(),
                found.rule().action(),
                found.rule().rollout().segment());
    }

    private Candidate inline(InlineRule asked) {
        Checks checks = new Checks();
        Checkpoint checkpoint = checks.oneOf("checkpoint", asked.checkpoint(), Checkpoint.class);
        RuleAction action = checks.oneOf("action", asked.action(), RuleAction.class);
        checks.storable("condition", asked.condition()).done();
        Candidate candidate = new Candidate(asked.id(), null, checkpoint, asked.condition(), action, null);
        rules.compile(candidate.definition());
        return candidate;
    }

    BacktestJob get(String jobId) {
        return store.find(BacktestJob.idOf(jobId))
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "There is no back-test " + jobId + "."));
    }

    /** @throws ApiException {@code JOB_NOT_FINISHED} unless the job has succeeded */
    BacktestResult result(BacktestJob job) {
        if (job.status() != Status.SUCCEEDED) {
            throw new ApiException(
                    ErrorCode.JOB_NOT_FINISHED, job.name() + " is " + job.status() + ", so it has no results.");
        }
        return store.result(job.id());
    }

    Page<BacktestJob> list(String status, Integer limit, String cursor) {
        Checks checks = new Checks();
        List<Status> statuses =
                status == null ? List.of(Status.values()) : listOf(checks.oneOf("status", status, Status.class));
        checks.done();
        int size = Page.limit(limit);
        long before = Page.position(cursor, Long.MAX_VALUE, Long::parseLong);
        return Page.of(store.list(statuses, before, size + 1), size, job -> Long.toString(job.id()), job -> job);
    }

    private static List<Status> listOf(Status status) {
        return status == null ? List.of() : List.of(status);
    }

    BacktestJob cancel(String jobId) {
        store.cancel(get(jobId).id());
        return get(jobId);
    }
}
