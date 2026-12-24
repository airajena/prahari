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

    /** All diagnostics in the spec's text format (§10.1), one block per message. */
    public String format() {
        String id = rule.id() == null || rule.id().isBlank() ? "<rule>" : rule.id();
        String condition = rule.condition() == null ? "" : rule.condition();
        return diagnostics.stream().map(d -> d.format(id, condition)).collect(Collectors.joining("\n"));
    }
}
