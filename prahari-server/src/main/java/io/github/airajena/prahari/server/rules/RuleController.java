package io.github.airajena.prahari.server.rules;

import io.github.airajena.prahari.server.rules.RuleViews.HistoryItem;
import io.github.airajena.prahari.server.rules.RuleViews.RuleListItem;
import io.github.airajena.prahari.server.rules.RuleViews.RuleView;
import io.github.airajena.prahari.server.rules.RuleViews.ValidationView;
import io.github.airajena.prahari.server.web.AuditLog;
import io.github.airajena.prahari.server.web.Caller;
import io.github.airajena.prahari.server.web.Page;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The rule endpoints (05 §3.5). */
@RestController
@RequestMapping("/api/v1/rules")
class RuleController {

    record CreateRequest(String id, String checkpoint, String condition, String action, String description) {}

    record EditRequest(Integer baseVersion, String condition, String action, String description) {}

    /** @param skipBackfill {@code true} to go LIVE although a counter still shows too little */
    record ModeRequest(String mode, String reason, Boolean skipBackfill) {}

    /** Both values are set, so a missing {@code segment} removes the one there was. */
    record RolloutRequest(Integer baseVersion, Integer rolloutPercent, String segment) {}

    record ValidateRequest(String id, String checkpoint, String condition, String action, String segment) {}

    private final RuleService rules;
    private final AuditLog audit;

    RuleController(RuleService rules, AuditLog audit) {
        this.rules = rules;
        this.audit = audit;
    }

    @PostMapping
    ResponseEntity<RuleView> create(
            @RequestBody CreateRequest request, @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        RuleView rule = audit.run(
                caller,
                "rule.create",
                "rule " + request.id(),
                () -> rules.create(request, caller.name()),
                RuleController::versionSaved);
        return ResponseEntity.created(URI.create("/api/v1/rules/" + rule.id())).body(rule);
    }

    @GetMapping("/{ruleId}")
    RuleView get(@PathVariable String ruleId, @RequestParam(required = false) Integer version) {
        return rules.get(ruleId, version);
    }

    @GetMapping
    Page<RuleListItem> list(
            @RequestParam(required = false) List<String> mode,
            @RequestParam(required = false) String checkpoint,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return rules.list(mode, checkpoint, limit, cursor);
    }

    @PutMapping("/{ruleId}")
    RuleView edit(
            @PathVariable String ruleId,
            @RequestBody EditRequest request,
            @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        return audit.run(
                caller,
                "rule.edit",
                "rule " + ruleId,
                () -> rules.edit(ruleId, request, caller.name()),
                RuleController::versionSaved);
    }

    @PutMapping("/{ruleId}/rollout")
    RuleView changeRollout(
            @PathVariable String ruleId,
            @RequestBody RolloutRequest request,
            @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        return audit.run(
                caller,
                "rule.rollout_change",
                "rule " + ruleId,
                () -> rules.changeRollout(ruleId, request, caller.name()),
                rule -> new AuditLog.Entry(
                        "rule " + rule.id() + " v" + rule.version(),
                        Map.of("mode", rule.mode(), "rolloutPercent", rule.rolloutPercent())));
    }

    @PostMapping("/{ruleId}/mode")
    RuleView changeMode(
            @PathVariable String ruleId,
            @RequestBody ModeRequest request,
            @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        return audit.run(
                        caller,
                        "rule.mode_change",
                        "rule " + ruleId,
                        () -> rules.changeMode(ruleId, request, caller.name()),
                        change -> new AuditLog.Entry(
                                "rule " + ruleId + " v" + change.rule().version(),
                                Map.of(
                                        "fromMode",
                                        change.from(),
                                        "toMode",
                                        change.rule().mode())))
                .rule();
    }

    @GetMapping("/{ruleId}/history")
    Page<HistoryItem> history(
            @PathVariable String ruleId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return rules.history(ruleId, limit, cursor);
    }

    @PostMapping("/validate")
    ValidationView validate(@RequestBody ValidateRequest request) {
        return rules.validate(request);
    }

    private static AuditLog.Entry versionSaved(RuleView rule) {
        return new AuditLog.Entry("rule " + rule.id() + " v" + rule.version(), Map.of("mode", rule.mode()));
    }
}
