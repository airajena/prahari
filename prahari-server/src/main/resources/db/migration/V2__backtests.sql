-- Back-tests as built in M10. Nothing ever wrote to these tables before, so nothing is lost.
--
-- A job keeps a copy of its rules, saved and inline ones in the order they were given. Rule versions never
-- change, so the copy cannot become wrong. The result is only ever written and read as a whole.

DROP TABLE backtest_results;

ALTER TABLE backtest_jobs
    DROP COLUMN candidate_rule_version_ids,
    DROP COLUMN inline_rules,
    DROP COLUMN warnings,
    ADD COLUMN rules JSONB NOT NULL CHECK (jsonb_array_length(rules) BETWEEN 1 AND 50),
    ADD COLUMN only_recorded_facts BOOLEAN NOT NULL,
    ADD COLUMN result JSONB,
    ADD CHECK ((status = 'SUCCEEDED') = (result IS NOT NULL));
