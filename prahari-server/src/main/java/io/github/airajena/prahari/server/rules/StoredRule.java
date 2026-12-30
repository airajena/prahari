package io.github.airajena.prahari.server.rules;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.rule.Rollout;
import io.github.airajena.prahari.core.rule.RuleAction;
import io.github.airajena.prahari.core.rule.RuleDefinition;
import io.github.airajena.prahari.core.rule.RuleMode;
import java.time.Instant;

/**
 * One version of a rule, with the rule's current mode.
 *
 * @param versionId identifies this version among all versions of all rules
 * @param createdAt when this version was saved, and by whom
 * @param ruleCreatedAt when the rule's first version was saved
 */
record StoredRule(
        String id,
        int version,
        long versionId,
        Checkpoint checkpoint,
        String condition,
        RuleAction action,
        String description,
        Rollout rollout,
        Instant createdAt,
        String createdBy,
        RuleMode mode,
        Instant modeChangedAt,
        Instant ruleCreatedAt) {

    RuleDefinition definition() {
        return new RuleDefinition(id, checkpoint, condition, action, mode, description, rollout);
    }
}
