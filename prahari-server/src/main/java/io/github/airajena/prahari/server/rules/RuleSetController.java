package io.github.airajena.prahari.server.rules;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.rule.RuleSetConfig;
import io.github.airajena.prahari.server.rules.RuleViews.CheckpointPlanView;
import io.github.airajena.prahari.server.rules.RuleViews.ConfigView;
import io.github.airajena.prahari.server.rules.RuleViews.RuleSetListItem;
import io.github.airajena.prahari.server.rules.RuleViews.RuleSetRule;
import io.github.airajena.prahari.server.rules.RuleViews.RuleSetView;
import io.github.airajena.prahari.server.rules.RuleViews.Summary;
import io.github.airajena.prahari.server.web.AuditLog;
import io.github.airajena.prahari.server.web.Caller;
import io.github.airajena.prahari.server.web.Page;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Publish, list and roll back rule sets (05 §3.6). */
@RestController
@RequestMapping("/api/v1/rule-sets")
class RuleSetController {

    record ConfigRequest(Integer timeLimitMs, Long fallbackThresholdPaise) {}

    record PublishRequest(String comment, ConfigRequest config, Long expectedCurrentVersion) {}

    record RollbackRequest(String comment, Long expectedCurrentVersion) {}

    private final Publisher publisher;
    private final AuditLog audit;

    RuleSetController(Publisher publisher, AuditLog audit) {
        this.publisher = publisher;
        this.audit = audit;
    }

    @PostMapping
    ResponseEntity<RuleSetView> publish(
            @RequestBody(required = false) PublishRequest body, @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        PublishRequest request = body == null ? new PublishRequest(null, null, null) : body;
        return publish("ruleset.publish", "ruleset", caller, () -> publisher.publish(request, caller.name()));
    }

    @PostMapping("/{version}/rollback")
    ResponseEntity<RuleSetView> rollback(
            @PathVariable long version,
            @RequestBody(required = false) RollbackRequest body,
            @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        RollbackRequest request = body == null ? new RollbackRequest(null, null) : body;
        return publish(
                "ruleset.rollback",
                "ruleset " + version,
                caller,
                () -> publisher.rollback(version, request, caller.name()));
    }

    private ResponseEntity<RuleSetView> publish(
            String action, String target, Caller caller, Supplier<Publisher.Published> change) {
        Publisher.Published done = audit.run(caller, action, target, change, RuleSetController::auditEntry);
        long version = done.header().version();
        return ResponseEntity.created(URI.create("/api/v1/rule-sets/" + version))
                .body(view(done, false));
    }

    private static AuditLog.Entry auditEntry(Publisher.Published done) {
        RuleSetStore.Header header = done.header();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("live", header.live());
        details.put("shadow", header.shadow());
        ConfigView config = config(header.config());
        details.put(
                "config",
                Map.of("timeLimitMs", config.timeLimitMs(), "fallbackThresholdPaise", config.fallbackThresholdPaise()));
        if (header.rollbackOf() != null) {
            details.put("rollbackOf", header.rollbackOf());
        }
        return new AuditLog.Entry("ruleset " + header.version(), details);
    }

    @GetMapping
    Page<RuleSetListItem> list(
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        long active = publisher.activeVersion();
        Page<RuleSetStore.Header> page = publisher.list(limit, cursor);
        List<RuleSetListItem> items = page.items().stream()
                .map(h -> new RuleSetListItem(
                        h.version(),
                        h.publishedAt(),
                        h.publishedBy(),
                        h.comment(),
                        new Summary(h.live(), h.shadow()),
                        h.rollbackOf(),
                        h.version() == active))
                .toList();
        return new Page<>(items, page.nextCursor());
    }

    @GetMapping("/{version}")
    RuleSetView get(@PathVariable long version) {
        return view(publisher.get(version), true);
    }

    @GetMapping("/current")
    RuleSetView current() {
        return view(publisher.get(publisher.activeVersion()), true);
    }

    /** @param full a rule set that is read on its own shows its conditions; the answer to a publish its warnings */
    private RuleSetView view(Publisher.Published set, boolean full) {
        RuleSetStore.Header header = set.header();
        Map<Checkpoint, CheckpointPlanView> plan = CheckpointPlanView.of(set.compiled());
        return new RuleSetView(
                header.version(),
                header.publishedAt(),
                header.publishedBy(),
                header.comment(),
                header.languageVersion(),
                header.rollbackOf(),
                config(header.config()),
                new Summary(header.live(), header.shadow()),
                set.rules().stream()
                        .map(r -> new RuleSetRule(
                                r.id(),
                                r.version(),
                                r.mode(),
                                r.rollout().percent(),
                                full ? r.rollout().segment() : null,
                                full ? r.action() : null,
                                full ? r.condition() : null))
                        .toList(),
                plan,
                full ? null : set.warnings(),
                full ? header.version() == publisher.activeVersion() : null);
    }

    private static ConfigView config(RuleSetConfig config) {
        return new ConfigView(config.timeLimit().toMillis(), config.fallbackThresholdPaise());
    }
}
