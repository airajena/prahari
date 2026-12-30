-- Gradual rollout (M13). Part of a version, like the condition, so a rule set always knows whom it was for.
-- Every version saved before this was for everyone.

ALTER TABLE rule_versions
    ADD COLUMN rollout_percent SMALLINT NOT NULL DEFAULT 100 CHECK (rollout_percent BETWEEN 0 AND 100),
    ADD COLUMN segment TEXT;  -- a condition over request fields, or NULL for all requests
