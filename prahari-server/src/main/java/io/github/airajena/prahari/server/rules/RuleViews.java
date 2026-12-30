package io.github.airajena.prahari.server.rules;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.rule.CheckpointPlan;
import io.github.airajena.prahari.core.rule.Diagnostic;
import io.github.airajena.prahari.core.rule.FeatureField;
import io.github.airajena.prahari.core.rule.FeaturePlan;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleMode;
import io.github.airajena.prahari.core.rule.RuleSet;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The JSON of the rule and rule-set endpoints (05 §3.5, §3.6). */
final class RuleViews {

    /** Who wrote a rule. V2 adds the assistant. */
    private static final String HUMAN = "HUMAN";

    private RuleViews() {}

    /** @param checkpoint {@code null} for a counter of outcomes, which belongs to none */
    record CounterView(String function, String entity, String window, Checkpoint checkpoint) {

        static CounterView of(CounterSpec spec) {
            return new CounterView(
                    spec.function(), lower(spec.entity()), spec.window().label(), checkpoint(spec.event()));
        }

        private static Checkpoint checkpoint(EventType event) {
            return event.isOutcome() ? null : Checkpoint.valueOf(event.name());
        }

        private static String lower(Enum<?> value) {
            return value.name().toLowerCase(Locale.ROOT);
        }
    }

    /** @param profileFields everything that Prahari looks up: profiles and the blocklist */
    record PlanView(List<CounterView> counters, List<String> profileFields, List<String> requestFields) {

        static PlanView of(FeaturePlan plan) {
            return new PlanView(counterViews(plan.counters()), names(plan.storedFields()), names(plan.requestFields()));
        }
    }

    record CheckpointPlanView(List<CounterView> read, List<CounterView> add, List<String> profileFields) {

        static Map<Checkpoint, CheckpointPlanView> of(RuleSet rules) {
            Map<Checkpoint, CheckpointPlanView> views = new EnumMap<>(Checkpoint.class);
            for (Checkpoint checkpoint : Checkpoint.values()) {
                CheckpointPlan plan = rules.plan(checkpoint);
                views.put(
                        checkpoint,
                        new CheckpointPlanView(
                                counterViews(plan.read()), counterViews(plan.add()), names(plan.storedFields())));
            }
            return views;
        }
    }

    private static List<CounterView> counterViews(List<CounterSpec> specs) {
        return specs.stream().map(CounterView::of).toList();
    }

    private static List<String> names(List<FeatureField> fields) {
        return fields.stream().map(FeatureField::fieldName).toList();
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Warning(String code, String message, Integer line, Integer column, List<String> rules) {

        static Warning of(String code, String message) {
            return new Warning(code, message, null, null, null);
        }

        static Warning of(Diagnostic d) {
            return new Warning("COMPILER_WARNING", d.message(), d.line(), d.column(), null);
        }
    }

    record RuleView(
            String id,
            int version,
            Checkpoint checkpoint,
            String condition,
            RuleAction action,
            RuleMode mode,
            String description,
            int rolloutPercent,
            String segment,
            String source,
            Instant createdAt,
            String createdBy,
            Instant modeChangedAt,
            PlanView featurePlan,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<Warning> warnings,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean effectiveAfterPublish) {

        static RuleView of(StoredRule rule, FeaturePlan plan) {
            return of(rule, plan, null, null);
        }

        static RuleView of(StoredRule r, FeaturePlan plan, List<Warning> warnings, Boolean effectiveAfterPublish) {
            return new RuleView(
                    r.id(),
                    r.version(),
                    r.checkpoint(),
                    r.condition(),
                    r.action(),
                    r.mode(),
                    r.description(),
                    r.rollout().percent(),
                    r.rollout().segment(),
                    HUMAN,
                    r.createdAt(),
                    r.createdBy(),
                    r.modeChangedAt(),
                    plan == null ? null : PlanView.of(plan),
                    warnings,
                    effectiveAfterPublish);
        }
    }

    record RuleListItem(
            String id,
            int version,
            Checkpoint checkpoint,
            RuleAction action,
            RuleMode mode,
            String description,
            int rolloutPercent,
            String source,
            Instant createdAt) {

        static RuleListItem of(StoredRule r) {
            return new RuleListItem(
                    r.id(),
                    r.version(),
                    r.checkpoint(),
                    r.action(),
                    r.mode(),
                    r.description(),
                    r.rollout().percent(),
                    HUMAN,
                    r.createdAt());
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record HistoryItem(
            String type,
            Instant at,
            String by,
            Integer version,
            String condition,
            String action,
            String description,
            Integer rolloutPercent,
            String segment,
            String fromMode,
            String toMode,
            String reason) {

        static HistoryItem of(RuleStore.Event e) {
            return new HistoryItem(
                    e.version() == null ? "MODE_CHANGED" : "VERSION_CREATED",
                    e.at(),
                    e.by(),
                    e.version(),
                    e.condition(),
                    e.action(),
                    e.description(),
                    e.rolloutPercent(),
                    e.segment(),
                    e.fromMode(),
                    e.toMode(),
                    e.reason());
        }
    }

    record ValidationView(boolean valid, List<ValidationError> errors, List<Warning> warnings, PlanView featurePlan) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ValidationError(String field, Integer line, Integer column, String message, String text) {}

    record ConfigView(long timeLimitMs, long fallbackThresholdPaise) {}

    record Summary(int live, int shadow) {}

    /** {@code segment}, {@code action} and {@code condition} are left out right after a publish. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record RuleSetRule(
            String id,
            int version,
            RuleMode mode,
            int rolloutPercent,
            String segment,
            RuleAction action,
            String condition) {}

    record RuleSetView(
            long version,
            Instant publishedAt,
            String publishedBy,
            String comment,
            int languageVersion,
            Long rollbackOf,
            ConfigView config,
            Summary summary,
            List<RuleSetRule> rules,
            Map<Checkpoint, CheckpointPlanView> featurePlan,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<Warning> warnings,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean active) {}

    record RuleSetListItem(
            long version,
            Instant publishedAt,
            String publishedBy,
            String comment,
            Summary summary,
            Long rollbackOf,
            boolean active) {}
}
