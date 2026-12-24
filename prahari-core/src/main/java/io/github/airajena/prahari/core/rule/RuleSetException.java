package io.github.airajena.prahari.core.rule;

import java.util.List;

/** A rule set could not be built; nothing changes (FR-33). Lists every problem found. */
public final class RuleSetException extends Exception {

    private static final long serialVersionUID = 1L;

    private final transient List<String> problems;

    RuleSetException(List<String> problems) {
        super(String.join("\n", problems));
        this.problems = List.copyOf(problems);
    }

    public List<String> problems() {
        return problems;
    }
}
