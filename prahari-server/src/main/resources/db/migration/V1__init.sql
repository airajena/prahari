-- V1__init.sql : Prahari V1 schema
-- Money is BIGINT paise. Time is TIMESTAMPTZ (UTC). Defaults use clock_timestamp(), not now():
-- now() is the start of the transaction, so a change that waited for a lock would look older
-- than the change it waited for.

------------------------------------------------------------------
-- Rules and their versions
------------------------------------------------------------------
CREATE TABLE rules (
    rule_id      TEXT        PRIMARY KEY
                 CHECK (rule_id ~ '^[A-Z][A-Z0-9_]{2,63}$'
                        AND rule_id NOT LIKE 'FALLBACK\_%'),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    created_by   TEXT        NOT NULL
);

CREATE TABLE rule_versions (
    rule_version_id BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    rule_id         TEXT        NOT NULL REFERENCES rules (rule_id),
    version_no      INT         NOT NULL CHECK (version_no >= 1),
    checkpoint      TEXT        NOT NULL
                    CHECK (checkpoint IN ('PAYMENT', 'ADD_PAYEE')),
    action          TEXT        NOT NULL
                    CHECK (action IN ('CHALLENGE', 'REVIEW', 'BLOCK')),
    condition       TEXT        NOT NULL,   -- exactly as the analyst wrote it
    description     TEXT        NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    created_by      TEXT        NOT NULL,
    UNIQUE (rule_id, version_no)
);

-- Mode changes are not new versions (05 API spec, R5): they have their own history.
CREATE TABLE rule_mode_changes (
    change_id    BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    rule_id      TEXT        NOT NULL REFERENCES rules (rule_id),
    from_mode    TEXT        CHECK (from_mode IN ('DRAFT', 'SHADOW', 'LIVE', 'DISABLED')),
                                        -- NULL on the first row (rule created as DRAFT)
    to_mode      TEXT        NOT NULL
                 CHECK (to_mode IN ('DRAFT', 'SHADOW', 'LIVE', 'DISABLED')),
    reason       TEXT,
    changed_at   TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    changed_by   TEXT        NOT NULL
);
CREATE INDEX rule_mode_changes_by_rule ON rule_mode_changes (rule_id, change_id);

------------------------------------------------------------------
-- Published rule sets
------------------------------------------------------------------
CREATE TABLE rule_sets (
    rule_set_version         BIGINT      PRIMARY KEY CHECK (rule_set_version >= 1),
    published_at             TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    published_by             TEXT        NOT NULL,
    time_limit_ms            INT         NOT NULL DEFAULT 20
                             CHECK (time_limit_ms BETWEEN 1 AND 200),
    fallback_threshold_paise BIGINT      NOT NULL DEFAULT 200000   -- ₹2,000
                             CHECK (fallback_threshold_paise >= 0),
    rollback_of              BIGINT      REFERENCES rule_sets (rule_set_version),
    feature_table            JSONB       NOT NULL,  -- feature names in index order
    language_version         SMALLINT    NOT NULL DEFAULT 1,  -- 04 §15
    note                     TEXT
);

CREATE TABLE rule_set_rules (
    rule_set_version BIGINT   NOT NULL REFERENCES rule_sets (rule_set_version),
    position         SMALLINT NOT NULL CHECK (position >= 0),
    rule_version_id  BIGINT   NOT NULL REFERENCES rule_versions (rule_version_id),
    mode             TEXT     NOT NULL CHECK (mode IN ('SHADOW', 'LIVE')),  -- mode at publish
    PRIMARY KEY (rule_set_version, position),
    UNIQUE (rule_set_version, rule_version_id)
);
CREATE INDEX rule_set_rules_by_rule_version ON rule_set_rules (rule_version_id);

------------------------------------------------------------------
-- Profiles (slow-changing facts, refreshed nightly)
------------------------------------------------------------------
CREATE TABLE profile_loads (
    profile_version BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    status          TEXT        NOT NULL
                    CHECK (status IN ('WRITING', 'READY', 'ACTIVE', 'RETIRED', 'FAILED')),
    source          TEXT        NOT NULL,   -- 'simulator' or 'nightly-batch'
    as_of_date      DATE        NOT NULL,   -- facts describe data up to the end of this day
    user_count      INT,                    -- filled in when status becomes READY
    payee_count     INT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    ready_at        TIMESTAMPTZ,
    activated_at    TIMESTAMPTZ,
    error_message   TEXT
);
-- At most one ACTIVE profile version at any time.
CREATE UNIQUE INDEX profile_loads_one_active
    ON profile_loads ((true)) WHERE status = 'ACTIVE';

-- Columns match the profile fields in 04 Rule language spec §7.2 exactly.
-- profile.*.exists is not a column: it is true when a row is found.
CREATE TABLE profiles_user (
    profile_version       BIGINT   NOT NULL
                          REFERENCES profile_loads (profile_version) ON DELETE CASCADE,
    user_id               TEXT     NOT NULL,
    account_age_days      INT      NOT NULL CHECK (account_age_days >= 0),
    txn_count_30d         INT      NOT NULL CHECK (txn_count_30d >= 0),
    avg_amount_30d_paise  BIGINT   NOT NULL CHECK (avg_amount_30d_paise >= 0),
    max_amount_30d_paise  BIGINT   NOT NULL CHECK (max_amount_30d_paise >= 0),
    PRIMARY KEY (profile_version, user_id)
);

CREATE TABLE profiles_payee (
    profile_version        BIGINT  NOT NULL
                           REFERENCES profile_loads (profile_version) ON DELETE CASCADE,
    payee_id               TEXT    NOT NULL,
    account_age_days       INT     NOT NULL CHECK (account_age_days >= 0),
    distinct_payers_30d    INT     NOT NULL CHECK (distinct_payers_30d >= 0),
    is_merchant            BOOLEAN NOT NULL DEFAULT false,
    PRIMARY KEY (profile_version, payee_id)
);

------------------------------------------------------------------
-- Back-testing
------------------------------------------------------------------
CREATE TABLE backtest_jobs (
    job_id                     BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    status                     TEXT        NOT NULL DEFAULT 'QUEUED'
                               CHECK (status IN ('QUEUED', 'RUNNING', 'SUCCEEDED',
                                                 'FAILED', 'CANCELLED')),
    range_from                 TIMESTAMPTZ NOT NULL,
    range_to                   TIMESTAMPTZ NOT NULL,
    candidate_rule_version_ids BIGINT[]    NOT NULL DEFAULT '{}',  -- saved rules
    inline_rules               JSONB       NOT NULL DEFAULT '[]',  -- rules sent inline (05 B1)
    replay_mode                TEXT        CHECK (replay_mode IN ('FACTS', 'RECOMPUTE')),
    label_file                 TEXT,       -- optional labels file name (plain name, no folders)
    progress_pct               SMALLINT    NOT NULL DEFAULT 0
                               CHECK (progress_pct BETWEEN 0 AND 100),
    records_read               BIGINT      NOT NULL DEFAULT 0,
    warnings                   JSONB       NOT NULL DEFAULT '[]',
    error_message              TEXT,
    requested_by               TEXT        NOT NULL,
    created_at                 TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    started_at                 TIMESTAMPTZ,
    finished_at                TIMESTAMPTZ,
    CHECK (range_to > range_from),
    CHECK (cardinality(candidate_rule_version_ids) + jsonb_array_length(inline_rules)
           BETWEEN 1 AND 50)
);
-- The worker asks "what is the oldest job waiting?" This index answers it instantly.
CREATE INDEX backtest_jobs_pending
    ON backtest_jobs (created_at) WHERE status IN ('QUEUED', 'RUNNING');
CREATE INDEX backtest_jobs_recent ON backtest_jobs (created_at DESC);

CREATE TABLE backtest_results (
    job_id               BIGINT   NOT NULL REFERENCES backtest_jobs (job_id) ON DELETE CASCADE,
    position             SMALLINT NOT NULL,   -- index in the job's candidate list
    rule_id              TEXT     NOT NULL,
    rule_version_id      BIGINT   REFERENCES rule_versions (rule_version_id),  -- NULL for an inline rule
    requests_evaluated   BIGINT   NOT NULL,
    matched              BIGINT   NOT NULL,
    matched_amount_paise BIGINT   NOT NULL,
    labelled_requests    BIGINT,              -- NULL when no label file was given
    frauds_total         BIGINT,
    frauds_caught        BIGINT,
    honest_total         BIGINT,
    honest_affected      BIGINT,
    caught_by_scenario   JSONB,               -- {"ACCOUNT_TAKEOVER": 120, ...}
    recomputed_not_live  TEXT[]   NOT NULL DEFAULT '{}',  -- counters rebuilt but never live
    sample_request_ids   TEXT[]   NOT NULL DEFAULT '{}',  -- up to 20 matches to inspect
    PRIMARY KEY (job_id, position)
);
