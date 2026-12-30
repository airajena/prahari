package io.github.airajena.prahari.server.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.airajena.prahari.core.rule.Diagnostic;
import io.github.airajena.prahari.core.rule.RuleDefinition;

/**
 * One specific problem in an error answer (05 §3.3). {@code line} and {@code column} are set for
 * problems in a rule's condition or segment.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ErrorDetail(String ruleId, String field, Integer line, Integer column, String message) {

    static ErrorDetail field(String field, String message) {
        return new ErrorDetail(null, field, null, null, message);
    }

    public static ErrorDetail general(String message) {
        return new ErrorDetail(null, null, null, null, message);
    }

    public static ErrorDetail of(RuleDefinition rule, Diagnostic d) {
        return d.hasPosition()
                ? new ErrorDetail(
                        rule.id(), d.field() == null ? "condition" : d.field(), d.line(), d.column(), d.message())
                : new ErrorDetail(rule.id(), d.field(), null, null, d.message());
    }
}
