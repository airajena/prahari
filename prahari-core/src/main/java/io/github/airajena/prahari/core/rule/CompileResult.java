package io.github.airajena.prahari.core.rule;

import java.util.List;
import java.util.stream.Collectors;

/** What compiling one rule produced: the compiled rule if it is valid, and every diagnostic. */
public record CompileResult(RuleDefinition rule, CompiledRule compiled, List<Diagnostic> diagnostics) {

    public CompileResult {
        diagnostics = List.copyOf(diagnostics);
    }

    public boolean isSuccess() {
        return compiled != null;
    }

    /** The text that a message with a position points into. */
    private String source(Diagnostic d) {
        String source = d.field() == null ? rule.condition() : rule.rollout().segment();
        return source == null ? "" : source;
    }

    /** All diagnostics in the spec's text format (§10.1), one block per message. */
    public String format() {
        String id = rule.id() == null || rule.id().isBlank() ? "<rule>" : rule.id();
        return diagnostics.stream().map(d -> d.format(id, source(d))).collect(Collectors.joining("\n"));
    }
}
