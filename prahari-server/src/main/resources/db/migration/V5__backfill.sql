-- Backfills: filling the new counters of a rule from the journal (FR-37).
--
-- A job keeps a copy of the counters it fills. That a counter was filled is known only from here, so finished
-- jobs stay.

CREATE TABLE backfill_jobs (
    job_id        BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    rule_id       TEXT        NOT NULL REFERENCES rules (rule_id),
    counters      JSONB       NOT NULL CHECK (jsonb_array_length(counters) > 0),
    status        TEXT        NOT NULL DEFAULT 'QUEUED'
                  CHECK (status IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')),
    records_read  BIGINT      NOT NULL DEFAULT 0,
    keys_filled   BIGINT      NOT NULL DEFAULT 0,   -- one key can have several counters, and each is one here
    error_message TEXT,
    requested_by  TEXT        NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    started_at    TIMESTAMPTZ,
    finished_at   TIMESTAMPTZ
);

CREATE INDEX backfill_jobs_pending ON backfill_jobs (job_id) WHERE status IN ('QUEUED', 'RUNNING');
