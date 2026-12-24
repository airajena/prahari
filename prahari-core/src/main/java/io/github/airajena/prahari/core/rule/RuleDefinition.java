package io.github.airajena.prahari.core.rule;

import io.github.airajena.prahari.core.Checkpoint;
import java.util.Objects;

/**
 * A rule as the analyst wrote it (spec §2.2, FR-26). The compiler validates the text fields and
 * reports problems as diagnostics, so a bad ID or description is reported like a bad condition.
 */
public record RuleDefinition(
        String id, Checkpoint checkpoint, String condition, RuleAction action, RuleMode mode, String description) {

    public RuleDefinition {
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(mode, "mode");
    }
}
