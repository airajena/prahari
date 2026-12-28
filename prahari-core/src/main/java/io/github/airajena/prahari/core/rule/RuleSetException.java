package io.github.airajena.prahari.core.rule;

import java.util.List;
import java.util.stream.Stream;

/** A rule set could not be built; nothing changes (FR-33). Lists every problem found. */
public final class RuleSetException extends Exception {

    private static final long serialVersionUID = 1L;

    private final transient List<String> limits;
    private final transient List<CompileResult> failedRules;

    RuleSetException(List<String> limits, List<CompileResult> failedRules) {
        super(String.join("\n", problems(limits, failedRules)));
        this.limits = List.copyOf(limits);
        this.failedRules = List.copyOf(failedRules);
    }

    /** Every problem as text, one per limit or rule. */
    public List<String> problems() {
        return problems(limits, failedRules);
    }

    /** Problems of the set as a whole, such as too many counters. */
    public List<String> limits() {
        return limits;
    }

    /** The rules that do not compile, with their diagnostics. */
    public List<CompileResult> failedRules() {
        return failedRules;
    }

    private static List<String> problems(List<String> limits, List<CompileResult> failedRules) {
        return Stream.concat(limits.stream(), failedRules.stream().map(CompileResult::format))
                .toList();
    }
}
