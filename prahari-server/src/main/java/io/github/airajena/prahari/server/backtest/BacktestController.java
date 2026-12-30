package io.github.airajena.prahari.server.backtest;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.backtest.BacktestResult;
import io.github.airajena.prahari.core.backtest.BacktestResult.Outcome;
import io.github.airajena.prahari.core.backtest.BacktestResult.ScenarioCount;
import io.github.airajena.prahari.core.backtest.BacktestResult.Warning;
import io.github.airajena.prahari.core.backtest.DetectionReport;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.server.backtest.BacktestJob.Candidate;
import io.github.airajena.prahari.server.backtest.BacktestJob.Status;
import io.github.airajena.prahari.server.web.AuditLog;
import io.github.airajena.prahari.server.web.Caller;
import io.github.airajena.prahari.server.web.Page;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The back-test endpoints (05 §3.7). */
@RestController
@RequestMapping("/api/v1/backtests")
class BacktestController {

    record InlineRule(String id, String checkpoint, String condition, String action) {}

    /** Either a saved rule or an inline one. */
    record RuleRequest(String ruleId, Integer version, InlineRule inline) {}

    record StartRequest(Instant from, Instant to, List<RuleRequest> rules, String replayMode, String labelsFile) {}

    record QueuedView(String jobId, Status status, Instant createdAt, String createdBy, int positionInQueue) {}

    record JobView(
            String jobId,
            Status status,
            Instant from,
            Instant to,
            Instant createdAt,
            String createdBy,
            Instant startedAt,
            Instant finishedAt,
            int progressPercent,
            long eventsProcessed,
            BacktestResult.Mode replayMode,
            String failureMessage) {

        static JobView of(BacktestJob job) {
            return new JobView(
                    job.name(),
                    job.status(),
                    job.from(),
                    job.to(),
                    job.createdAt(),
                    job.requestedBy(),
                    job.startedAt(),
                    job.finishedAt(),
                    job.progressPercent(),
                    job.recordsRead(),
                    job.replayMode(),
                    job.failure());
        }
    }

    /** The numbers that need labels are left out without them. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record OutcomeView(
            long evaluated,
            long matched,
            long errors,
            long matchedAmountPaise,
            Long fraudCaught,
            Long fraudTotal,
            Long honestAffected,
            Long honestTotal,
            List<ScenarioCount> scenarios) {

        static OutcomeView of(Outcome outcome, boolean labelled) {
            return new OutcomeView(
                    outcome.evaluated(),
                    outcome.matched(),
                    outcome.errors(),
                    outcome.matchedAmountPaise(),
                    labelled ? outcome.matched(true) : null,
                    labelled ? outcome.total(true) : null,
                    labelled ? outcome.matched(false) : null,
                    labelled ? outcome.total(false) : null,
                    labelled ? outcome.scenarios() : null);
        }
    }

    enum Source {
        LIVE,
        RECOMPUTED_NOT_LIVE
    }

    record CounterUse(String counter, Source source) {}

    record RuleResult(
            String ruleId,
            Integer version,
            Checkpoint checkpoint,
            RuleAction action,
            @JsonUnwrapped OutcomeView outcome,
            List<CounterUse> counters,
            List<String> sampleRequestIds) {

        static RuleResult of(Candidate rule, Outcome outcome, boolean labelled) {
            return new RuleResult(
                    rule.ruleId(),
                    rule.version(),
                    rule.checkpoint(),
                    rule.action(),
                    OutcomeView.of(outcome, labelled),
                    outcome.counters().stream()
                            .map(use -> new CounterUse(
                                    text(use.counter()), use.live() ? Source.LIVE : Source.RECOMPUTED_NOT_LIVE))
                            .toList(),
                    outcome.sampleRequestIds());
        }
    }

    /** As in the warnings of a publish. Counters of outcomes belong to no checkpoint. */
    private static String text(CounterSpec counter) {
        return counter.event().isOutcome() ? counter.ruleText() : counter.ruleText() + " at " + counter.event();
    }

    record Range(Instant from, Instant to) {}

    record ResultsView(
            String jobId,
            Range range,
            BacktestResult.Mode replayMode,
            long requestsReplayed,
            long fallbacks,
            boolean labelsUsed,
            List<RuleResult> rules,
            OutcomeView allRules,
            List<Warning> warnings) {}

    private final BacktestService backtests;
    private final AuditLog audit;

    BacktestController(BacktestService backtests, AuditLog audit) {
        this.backtests = backtests;
        this.audit = audit;
    }

    @PostMapping
    ResponseEntity<QueuedView> start(
            @RequestBody StartRequest request, @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        BacktestStore.Queued queued = audit.run(
                caller,
                "backtest.start",
                "backtest",
                () -> backtests.start(request, caller.name()),
                done -> new AuditLog.Entry(
                        "backtest " + done.job().name(),
                        Map.of(
                                "from", done.job().from().toString(),
                                "to", done.job().to().toString(),
                                "rules",
                                        done.job().rules().stream()
                                                .map(Candidate::name)
                                                .toList())));
        BacktestJob job = queued.job();
        return ResponseEntity.accepted()
                .location(URI.create("/api/v1/backtests/" + job.name()))
                .body(new QueuedView(job.name(), job.status(), job.createdAt(), job.requestedBy(), queued.position()));
    }

    @GetMapping("/{jobId}")
    JobView get(@PathVariable String jobId) {
        return JobView.of(backtests.get(jobId));
    }

    @GetMapping("/{jobId}/results")
    ResultsView results(@PathVariable String jobId) {
        BacktestJob job = backtests.get(jobId);
        BacktestResult result = backtests.result(job);
        List<RuleResult> rules = new ArrayList<>();
        for (int i = 0; i < job.rules().size(); i++) {
            rules.add(RuleResult.of(job.rules().get(i), result.rules().get(i), result.labelled()));
        }
        return new ResultsView(
                job.name(),
                new Range(job.from(), job.to()),
                result.mode(),
                result.requests(),
                result.fallbacks(),
                result.labelled(),
                rules,
                OutcomeView.of(result.together(), result.labelled()),
                result.warnings());
    }

    /** The results as Markdown tables, for people (10 §11). */
    @GetMapping(path = "/{jobId}/report", produces = "text/markdown;charset=UTF-8")
    String report(@PathVariable String jobId) {
        BacktestJob job = backtests.get(jobId);
        return DetectionReport.markdown(
                job.from(), job.to(), job.rules().stream().map(Candidate::name).toList(), backtests.result(job));
    }

    @GetMapping
    Page<JobView> list(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        Page<BacktestJob> jobs = backtests.list(status, limit, cursor);
        return new Page<>(jobs.items().stream().map(JobView::of).toList(), jobs.nextCursor());
    }

    @PostMapping("/{jobId}/cancel")
    JobView cancel(@PathVariable String jobId, @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        return JobView.of(audit.run(
                caller,
                "backtest.cancel",
                "backtest " + jobId,
                () -> backtests.cancel(jobId),
                job -> new AuditLog.Entry("backtest " + job.name(), Map.of("status", job.status()))));
    }
}
