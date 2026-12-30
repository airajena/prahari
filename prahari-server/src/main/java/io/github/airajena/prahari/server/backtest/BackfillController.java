package io.github.airajena.prahari.server.backtest;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.rule.CompiledRule;
import io.github.airajena.prahari.core.rule.RuleSet;
import io.github.airajena.prahari.server.EngineHost;
import io.github.airajena.prahari.server.backtest.BackfillJob.Status;
import io.github.airajena.prahari.server.rules.ColdCounters;
import io.github.airajena.prahari.server.rules.CounterView;
import io.github.airajena.prahari.server.rules.RuleService;
import io.github.airajena.prahari.server.web.ApiException;
import io.github.airajena.prahari.server.web.AuditLog;
import io.github.airajena.prahari.server.web.Caller;
import io.github.airajena.prahari.server.web.Checks;
import io.github.airajena.prahari.server.web.ErrorCode;
import java.net.URI;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The backfill endpoints (05 V2-3, V2-4). {@link BackfillRunner} does the work. */
@RestController
@RequestMapping("/api/v1/backfills")
class BackfillController {

    record StartRequest(String ruleId) {}

    record JobView(
            String jobId,
            String ruleId,
            Status status,
            List<CounterView> counters,
            long eventsProcessed,
            long keysFilled,
            Instant startedAt,
            Instant finishedAt,
            String failureMessage) {

        static JobView of(BackfillJob job) {
            return new JobView(
                    job.name(),
                    job.ruleId(),
                    job.status(),
                    CounterView.of(job.counters()),
                    job.recordsRead(),
                    job.keysFilled(),
                    job.startedAt(),
                    job.finishedAt(),
                    job.failure());
        }

        /** There is nothing to do, so there is no job. */
        static JobView nothingCold(String ruleId) {
            return new JobView(null, ruleId, Status.SUCCEEDED, List.of(), 0, 0, null, null, null);
        }
    }

    private final BackfillStore store;
    private final BacktestWorker worker;
    private final RuleService rules;
    private final ColdCounters coldCounters;
    private final EngineHost host;
    private final AuditLog audit;

    BackfillController(
            BackfillStore store,
            BacktestWorker worker,
            RuleService rules,
            ColdCounters coldCounters,
            EngineHost host,
            AuditLog audit) {
        this.store = store;
        this.worker = worker;
        this.rules = rules;
        this.coldCounters = coldCounters;
        this.host = host;
        this.audit = audit;
    }

    @PostMapping
    ResponseEntity<JobView> start(
            @RequestBody StartRequest request, @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        new Checks().require(request.ruleId() != null, "ruleId", "is required").done();
        List<CounterSpec> cold = coldCounters.among(countersOf(request.ruleId()));
        if (cold.isEmpty()) {
            return ResponseEntity.ok(JobView.nothingCold(request.ruleId()));
        }
        BackfillJob job = audit.run(
                caller,
                "backfill.start",
                "rule " + request.ruleId(),
                () -> store.add(request.ruleId(), cold, caller.name())
                        .orElseThrow(() -> new ApiException(
                                ErrorCode.JOB_QUEUE_FULL, "Too many backfills are waiting. Try again later.")),
                added -> new AuditLog.Entry(
                        "backfill " + added.name(),
                        Map.of(
                                "ruleId",
                                added.ruleId(),
                                "counters",
                                added.counters().stream()
                                        .map(CounterSpec::toString)
                                        .toList())));
        worker.wake();
        return ResponseEntity.accepted()
                .location(URI.create("/api/v1/backfills/" + job.name()))
                .body(JobView.of(job));
    }

    /** As the active rule set has the rule, because only its counters are kept. */
    private List<CounterSpec> countersOf(String ruleId) {
        RuleSet active = host.engine().ruleSet();
        CompiledRule rule = Arrays.stream(Checkpoint.values())
                .flatMap(checkpoint -> active.rules(checkpoint).stream())
                .filter(r -> r.id().equals(ruleId))
                .findFirst()
                .orElse(null);
        if (rule == null) {
            rules.saved(ruleId, null); // or there is no such rule at all
            throw new ApiException(
                    ErrorCode.RULE_NOT_PUBLISHED,
                    ruleId + " is not in the active rule set, so its counters are not kept yet. Publish it first,"
                            + " for example as SHADOW.");
        }
        return rule.plan().counters();
    }

    @GetMapping("/{jobId}")
    JobView get(@PathVariable String jobId) {
        return JobView.of(store.find(BackfillJob.idOf(jobId))
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "There is no backfill " + jobId + ".")));
    }
}
