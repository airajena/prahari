package io.github.airajena.prahari.server.rules;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.rule.CompileResult;
import io.github.airajena.prahari.core.rule.CompiledRule;
import io.github.airajena.prahari.core.rule.Diagnostic;
import io.github.airajena.prahari.core.rule.FeaturePlan;
import io.github.airajena.prahari.core.rule.Rollout;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleCompiler;
import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.server.rules.RuleViews.HistoryItem;
import io.github.airajena.prahari.server.rules.RuleViews.PlanView;
import io.github.airajena.prahari.server.rules.RuleViews.RuleListItem;
import io.github.airajena.prahari.server.rules.RuleViews.RuleView;
import io.github.airajena.prahari.server.rules.RuleViews.ValidationError;
import io.github.airajena.prahari.server.rules.RuleViews.ValidationView;
import io.github.airajena.prahari.server.rules.RuleViews.Warning;
import io.github.airajena.prahari.server.web.ApiException;
import io.github.airajena.prahari.server.web.Checks;
import io.github.airajena.prahari.server.web.ErrorCode;
import io.github.airajena.prahari.server.web.ErrorDetail;
import io.github.airajena.prahari.server.web.Page;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Changes stored rules (05 R1 to R7). Nothing here touches live decisions: only a publish does. */
@Service
public class RuleService {

    /** A rule must be watched in SHADOW before it can go LIVE (05 R5). */
    private static final Map<RuleMode, Set<RuleMode>> ALLOWED_MODES = Map.of(
            RuleMode.DRAFT, EnumSet.of(RuleMode.SHADOW, RuleMode.DISABLED),
            RuleMode.SHADOW, EnumSet.of(RuleMode.LIVE, RuleMode.DRAFT, RuleMode.DISABLED),
            RuleMode.LIVE, EnumSet.of(RuleMode.SHADOW, RuleMode.DISABLED),
            RuleMode.DISABLED, EnumSet.of(RuleMode.DRAFT, RuleMode.SHADOW));

    private final RuleStore store;
    private final ColdCounters coldCounters;
    private final RuleCompiler compiler = new RuleCompiler();

    RuleService(RuleStore store, ColdCounters coldCounters) {
        this.store = store;
        this.coldCounters = coldCounters;
    }

    @Transactional
    public RuleView create(RuleController.CreateRequest request, String by) {
        Checks checks = new Checks();
        Checkpoint checkpoint = checks.oneOf("checkpoint", request.checkpoint(), Checkpoint.class);
        RuleAction action = checks.oneOf("action", request.action(), RuleAction.class);
        checks.storable("condition", request.condition())
                .storable("description", request.description())
                .done();
        CompiledRule compiled = compile(new RuleDefinition(
                request.id(), checkpoint, request.condition(), action, RuleMode.DRAFT, request.description()));
        try {
            store.insertRule(request.id(), by);
        } catch (DuplicateKeyException e) {
            throw new ApiException(ErrorCode.ALREADY_EXISTS, "There is already a rule " + request.id() + ".");
        }
        store.insertVersion(compiled.definition(), 1, by);
        store.insertMode(request.id(), null, RuleMode.DRAFT, null, by);
        return RuleView.of(find(request.id()), compiled.plan(), warnings(compiled), null);
    }

    @Transactional
    public RuleView edit(String ruleId, RuleController.EditRequest request, String by) {
        Checks checks = new Checks();
        RuleAction action = checks.oneOf("action", request.action(), RuleAction.class);
        checks.require(request.baseVersion() != null, "baseVersion", "is required")
                .storable("condition", request.condition())
                .storable("description", request.description())
                .done();
        StoredRule current = findLocked(ruleId, request.baseVersion());
        return saveNextVersion(
                current,
                new RuleDefinition(
                        ruleId,
                        current.checkpoint(),
                        request.condition(),
                        action,
                        current.mode(),
                        request.description(),
                        current.rollout()),
                by);
    }

    /** Saves the same rule for other payers or requests (05 V2-2). */
    @Transactional
    public RuleView changeRollout(String ruleId, RuleController.RolloutRequest request, String by) {
        Integer percent = request.rolloutPercent();
        new Checks()
                .require(request.baseVersion() != null, "baseVersion", "is required")
                .require(
                        percent != null && percent >= 0 && percent <= 100,
                        "rolloutPercent",
                        "is required and must be 0 to 100")
                .storable("segment", request.segment())
                .done();
        StoredRule current = findLocked(ruleId, request.baseVersion());
        return saveNextVersion(current, current.definition().with(new Rollout(percent, request.segment())), by);
    }

    private RuleView saveNextVersion(StoredRule current, RuleDefinition next, String by) {
        CompiledRule compiled = compile(next);
        store.insertVersion(compiled.definition(), current.version() + 1, by);
        List<Warning> warnings = new ArrayList<>(warnings(compiled));
        if (current.mode().isActive()) {
            warnings.add(Warning.of(
                    "UNPUBLISHED_CHANGE",
                    "This rule is " + current.mode() + ". The new version takes effect at the next publish."));
        }
        return RuleView.of(find(current.id()), compiled.plan(), warnings, null);
    }

    /** What a mode change did. */
    record ModeChange(RuleMode from, RuleView rule) {}

    @Transactional
    public ModeChange changeMode(String ruleId, RuleController.ModeRequest request, String by) {
        Checks checks = new Checks();
        RuleMode to = checks.oneOf("mode", request.mode(), RuleMode.class);
        checks.note("reason", request.reason()).done();
        StoredRule current = findLocked(ruleId);
        if (!ALLOWED_MODES.get(current.mode()).contains(to)) {
            throw new ApiException(
                    ErrorCode.INVALID_MODE_TRANSITION,
                    ruleId + " is " + current.mode() + " and cannot become " + to + ". It can become "
                            + ALLOWED_MODES.get(current.mode()) + ".");
        }
        if (to == RuleMode.LIVE && !Boolean.TRUE.equals(request.skipBackfill())) {
            requireWarmCounters(current);
        }
        store.insertMode(ruleId, current.mode(), to, request.reason(), by);
        StoredRule changed = find(ruleId);
        return new ModeChange(current.mode(), RuleView.of(changed, planOf(changed), null, true));
    }

    /** A rule with a counter that shows too little lets frauds pass, and nobody would notice (FR-37). */
    private void requireWarmCounters(StoredRule rule) {
        FeaturePlan plan = planOf(rule);
        List<CounterSpec> cold = plan == null ? List.of() : coldCounters.among(plan.counters());
        if (!cold.isEmpty()) {
            throw new ApiException(
                    ErrorCode.BACKFILL_REQUIRED,
                    "These counters are not kept long enough yet: "
                            + cold.stream().map(CounterSpec::toString).collect(Collectors.joining(", "))
                            + ". Publish the rule as SHADOW and fill them with POST /api/v1/backfills, or send"
                            + " skipBackfill to go LIVE anyway.");
        }
    }

    RuleView get(String ruleId, Integer version) {
        StoredRule rule = version(ruleId, version);
        return RuleView.of(rule, planOf(rule));
    }

    Page<RuleListItem> list(List<String> modes, String checkpoint, Integer limit, String cursor) {
        Checks checks = new Checks();
        List<RuleMode> wantedModes = modes == null
                ? List.of(RuleMode.values())
                : modes.stream()
                        .map(mode -> checks.oneOf("mode", mode, RuleMode.class))
                        .toList();
        List<Checkpoint> checkpoints = checkpoint == null
                ? List.of(Checkpoint.values())
                : Collections.singletonList(checks.oneOf("checkpoint", checkpoint, Checkpoint.class));
        checks.done();
        int size = Page.limit(limit);
        var after = Page.position(cursor, RuleStore.Position.NEWEST, RuleStore.Position::parse);
        return Page.of(
                store.list(wantedModes, checkpoints, after, size + 1),
                size,
                rule -> RuleStore.Position.of(rule.ruleCreatedAt(), rule.id()),
                RuleListItem::of);
    }

    Page<HistoryItem> history(String ruleId, Integer limit, String cursor) {
        find(ruleId);
        int size = Page.limit(limit);
        var after = Page.position(cursor, RuleStore.Position.NEWEST, text -> {
            var position = RuleStore.Position.parse(text);
            Long.parseLong(position.key());
            return position;
        });
        return Page.of(
                store.history(ruleId, after, size + 1),
                size,
                event -> RuleStore.Position.of(event.at(), event.id()),
                HistoryItem::of);
    }

    /** Compiles without saving. {@code id} and {@code action} are optional and only make messages nicer. */
    ValidationView validate(RuleController.ValidateRequest request) {
        Checks checks = new Checks();
        Checkpoint checkpoint = checks.oneOf("checkpoint", request.checkpoint(), Checkpoint.class);
        RuleAction action = request.action() == null
                ? RuleAction.REVIEW
                : checks.oneOf("action", request.action(), RuleAction.class);
        checks.require(request.condition() != null, "condition", "is required").done();
        String id = request.id() == null ? "RULE" : request.id();
        CompileResult result = compiler.compile(new RuleDefinition(
                id,
                checkpoint,
                request.condition(),
                action,
                RuleMode.DRAFT,
                "Only validated, never saved.",
                new Rollout(100, request.segment())));
        List<ValidationError> errors = result.diagnostics().stream()
                .filter(Diagnostic::isError)
                .map(d -> new ValidationError(
                        d.field(),
                        d.hasPosition() ? d.line() : null,
                        d.hasPosition() ? d.column() : null,
                        d.message(),
                        d.format(id, d.field() == null ? request.condition() : request.segment())
                                .lines()
                                .findFirst()
                                .orElse("")))
                .toList();
        List<Warning> warnings = result.diagnostics().stream()
                .filter(d -> !d.isError())
                .map(Warning::of)
                .toList();
        return new ValidationView(
                errors.isEmpty(),
                errors,
                warnings,
                result.isSuccess() ? PlanView.of(result.compiled().plan()) : null);
    }

    /** One version of a stored rule. */
    public record Saved(RuleDefinition rule, int version) {}

    /**
     * @param version {@code null} for the latest
     * @throws ApiException {@code NOT_FOUND}
     */
    public Saved saved(String ruleId, Integer version) {
        StoredRule rule = version(ruleId, version);
        return new Saved(rule.definition(), rule.version());
    }

    private StoredRule version(String ruleId, Integer version) {
        return version == null
                ? find(ruleId)
                : store.version(ruleId, version)
                        .orElseThrow(() -> new ApiException(
                                ErrorCode.NOT_FOUND, "There is no version " + version + " of a rule " + ruleId + "."));
    }

    private StoredRule find(String ruleId) {
        return store.latest(ruleId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "There is no rule " + ruleId + "."));
    }

    private StoredRule findLocked(String ruleId) {
        store.lock(ruleId);
        return find(ruleId);
    }

    private StoredRule findLocked(String ruleId, int baseVersion) {
        StoredRule current = findLocked(ruleId);
        if (current.version() != baseVersion) {
            throw new ApiException(
                    ErrorCode.VERSION_CONFLICT,
                    "The latest version of " + ruleId + " is " + current.version() + ", not " + baseVersion
                            + ". Read it again and repeat your edit.");
        }
        return current;
    }

    /**
     * What a stored rule reads, or {@code null} if it does not compile any more. Such a rule must stay
     * readable, and it must still be possible to disable it.
     */
    private FeaturePlan planOf(StoredRule rule) {
        CompileResult result = compiler.compile(rule.definition());
        return result.isSuccess() ? result.compiled().plan() : null;
    }

    /** @throws ApiException {@code VALIDATION_FAILED} or {@code RULE_COMPILE_FAILED} */
    public CompiledRule compile(RuleDefinition rule) {
        CompileResult result = compiler.compile(rule);
        if (result.isSuccess()) {
            return result.compiled();
        }
        List<Diagnostic> errors =
                result.diagnostics().stream().filter(Diagnostic::isError).toList();
        List<ErrorDetail> details =
                errors.stream().map(d -> ErrorDetail.of(rule, d)).toList();
        if (!errors.stream().allMatch(Diagnostic::hasPosition)) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "The request is not valid.", details);
        }
        throw new ApiException(
                ErrorCode.RULE_COMPILE_FAILED,
                "The rule has " + errors.size() + (errors.size() == 1 ? " error." : " errors."),
                details);
    }

    private static List<Warning> warnings(CompiledRule rule) {
        return rule.warnings().stream().map(Warning::of).toList();
    }
}
