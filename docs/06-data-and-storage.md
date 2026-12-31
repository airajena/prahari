# 06 · Data and storage

> **What is this document?**
> Exactly what Prahari stores, where, in what format, and for how long: the Postgres tables, the journal files on disk, the in-memory counter layout, snapshots and the simulator's label files.
> Often called a **data model**, **schema doc** or **storage design**. On many teams it is a section of the design doc. We keep it separate because file formats need byte-level detail, and that detail would drown the [design doc](03-design-doc.md).

| | |
|---|---|
| **Status** | Draft v1 |
| **Owner** | Aira Jena |
| **Last updated** | 2026-12-24 |
| **Builds on** | [03 Design doc](03-design-doc.md) §7 (counters), §8 (replay), §9 (journal), §12 (idempotency), §13 (recovery) |
| **Requirements** | FR-11 to FR-25, FR-32 to FR-45, FR-49, NFR-4 to NFR-7 in [02 Requirements spec](02-requirements-spec.md) |

---

## 1. What we store, at a glance

Prahari keeps data in four places. Each place is chosen for how the data is used.

| Place | What lives there | Why there |
|---|---|---|
| **Memory** (Java heap) | Counters, idempotency cache, current profiles, blocklist, current rule set | Read on every decision. Must be microseconds away. Rebuilt after a crash. |
| **Journal files** (local disk) | Every decision and its facts, every outcome | High volume. Written once, read in order. Appending to a file is the fastest durable write. |
| **PostgreSQL** | Rules, rule sets, profiles, the blocklist, back-test jobs and results | Low volume. Needs queries, history and transactions. |
| **Other local files** | Snapshots, simulator label files | Large blobs written and read whole. No need for a database. |

```mermaid
flowchart LR
    subgraph MEM["Memory: lost on crash, rebuilt on start"]
        C[Counters in shards]
        I[Idempotency cache]
        P[Profile store]
        R[Current rule set]
    end
    subgraph DISK["Local disk"]
        J[Journal segments<br/>7 days]
        S[Snapshots<br/>every 5 min]
        L[Simulator label files]
    end
    subgraph PG["PostgreSQL"]
        T1[Rules, rule versions,<br/>rule sets]
        T2[Profiles<br/>last 7 versions]
        T3[Back-test jobs<br/>and results]
    end
    J -- "recompute (last 24 h)" --> C
    J -- "last 10 min" --> I
    S -- "fast recovery" --> C
    T2 -- "startup / reload" --> P
    T1 -- "startup / publish" --> R
```

**The one rule to remember:** the journal and Postgres are the *source of truth*. Memory is a fast copy that can always be rebuilt from them.

---

## 2. PostgreSQL

### 2.1 Conventions used in every table

| Convention | Rule | Why |
|---|---|---|
| **Money** | `BIGINT` paise, never `NUMERIC` or `REAL`. Column names end in `_paise`. | Same as the Java code: whole numbers, no rounding ([ADR-011](adr/ADR-011-money-as-paise.md)). ₹2,000 is stored as `200000`. |
| **Time** | `TIMESTAMPTZ`, always written in UTC. Defaults are `clock_timestamp()`, not `now()`: `now()` is the start of the transaction, so a change that waited for a lock would look older than the change it waited for. | No time-zone surprises. Daylight-saving time can't break anything. |
| **IDs the database generates** | `BIGINT GENERATED ALWAYS AS IDENTITY` | The modern Postgres way to auto-number rows. (Older code uses `BIGSERIAL`; same idea.) |
| **Fixed lists of values** (modes, statuses) | `TEXT` plus a `CHECK (... IN (...))` constraint | Easier to change later than Postgres `ENUM` types, and still rejects typos. |
| **Who did it** | `created_by` / `published_by` hold the API key's `name` | So every change can be traced to a person. API keys themselves are not in Postgres: they come from configuration ([12 Security and privacy](12-security-and-privacy.md) §6). |
| **Migrations** | Flyway files in `prahari-server/src/main/resources/db/migration/` | Flyway runs each file once, in order, and records which ones ran. |

> **Watch out:** in Flyway, `V1__init.sql` means "migration number 1". It has nothing to do with Prahari's Version 1 or Version 2. `V3__blocklist.sql` belongs to Prahari's Version 2 (§2.6).

### 2.2 The V1 schema: `V1__init.sql`

```sql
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
    rules                      JSONB       NOT NULL    -- a copy of every rule, in request order
                               CHECK (jsonb_array_length(rules) BETWEEN 1 AND 50),
    only_recorded_facts        BOOLEAN     NOT NULL,   -- replayMode FACTS
    replay_mode                TEXT        CHECK (replay_mode IN ('FACTS', 'RECOMPUTE')),
    label_file                 TEXT,       -- optional labels file name (plain name, no folders)
    progress_pct               SMALLINT    NOT NULL DEFAULT 0
                               CHECK (progress_pct BETWEEN 0 AND 100),
    records_read               BIGINT      NOT NULL DEFAULT 0,
    result                     JSONB,                  -- everything 05 B3 answers
    error_message              TEXT,
    requested_by               TEXT        NOT NULL,
    created_at                 TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    started_at                 TIMESTAMPTZ,
    finished_at                TIMESTAMPTZ,
    CHECK (range_to > range_from),
    CHECK ((status = 'SUCCEEDED') = (result IS NOT NULL))
);
-- The worker asks "what is the oldest job waiting?" This index answers it instantly.
CREATE INDEX backtest_jobs_pending
    ON backtest_jobs (created_at) WHERE status IN ('QUEUED', 'RUNNING');
CREATE INDEX backtest_jobs_recent ON backtest_jobs (created_at DESC);
```

There is **no API key table**. Admin API keys are `name:SHA-256-hash` pairs read from an environment variable or an external config file at startup ([12 Security and privacy](12-security-and-privacy.md) §6). Postgres only sees a key's **name**, in the `created_by` / `published_by` / `requested_by` columns.

### 2.3 Each table in plain English

#### `rules`: one row per rule, ever

A rule is a named idea, like `ATO_NEW_DEVICE_BIG_AMOUNT`. This table only says "this rule exists, and who created it". Everything else lives in versions and mode changes.

| Column | Meaning |
|---|---|
| `rule_id` | The rule's permanent name, in the format of [04 Rule language spec](04-rule-language-spec.md) §2: uppercase letters, digits and `_`, starting with a letter, 3 to 64 characters, never starting with `FALLBACK_`. It appears in reason codes and dashboards, so it never changes. |
| `created_at`, `created_by` | When, and by which API key, the rule was first created. |

#### `rule_versions`: every edit to a rule

**Every edit creates a new row**: changing the condition, action, description, rollout percentage or segment (FR-32, FR-36). This is the `version` the API shows ([05 API spec](05-api-spec.md) R4). Old rows are never updated or deleted. So the full history of a rule's content is "all its rows, ordered by `version_no`", and its current content is the row with the highest `version_no`.

| Column | Meaning |
|---|---|
| `rule_version_id` | Unique number for this exact version. Rule sets point to this. |
| `rule_id` | Which rule this is a version of. |
| `version_no` | 1, 2, 3… within one rule. |
| `checkpoint`, `action` | Where the rule runs and what a match does. |
| `condition` | The rule's condition exactly as the analyst wrote it ([04 Rule language spec](04-rule-language-spec.md)). |
| `description` | What the rule is for, in plain words. |
| `created_at`, `created_by` | When and by whom. |

A version is saved only if it compiles. The validate step runs first, so broken rule text never reaches the table (FR-27, FR-28).

#### `rule_mode_changes`: every mode change

A mode change (`DRAFT`, `SHADOW`, `LIVE`, `DISABLED`, FR-31) is **not** a new version ([05 API spec](05-api-spec.md) R5). Each change adds one row here with `from_mode`, `to_mode`, the analyst's `reason`, and when and by whom. A rule's **current mode** is its newest row. Creating a rule writes the first row (`from_mode` NULL, `to_mode` `DRAFT`). Together, `rule_versions` and `rule_mode_changes` give the rule history the API shows (R6).

#### `rule_sets`: every publish

A rule set is the frozen bundle of rules that was live at one moment. Each publish (and each rollback) adds one row. The **active** rule set is the one the engine runs. That is the row with the highest `rule_set_version`, except if a publish was saved but its answer got lost before the swap; the next publish or restart then catches up.

| Column | Meaning |
|---|---|
| `rule_set_version` | 1, 2, 3… without gaps. The server picks the number, because the compiled rule set carries it before it is saved. It is written into every journal record and every decision response (FR-4). |
| `published_at`, `published_by` | When and by whom. |
| `time_limit_ms` | The decision time limit for this rule set. Default 20 ms (FR-7, FR-10). |
| `fallback_threshold_paise` | Fallback answer is `ALLOW` at or below this amount, else `REVIEW`. Default 200,000 paise = ₹2,000 (FR-8, FR-10). |
| `rollback_of` | If this publish was a rollback, the older version it copied. Otherwise NULL (FR-35). |
| `feature_table` | A JSON list of feature names: all counters, then all profile fields, for example `["count(user, 1h, PAYMENT)", "profile.user.max_amount_30d", ...]`. Compiling the same rules again gives the same order. Journal records store a feature's *position* in this list instead of its name, to save space. This column lets anyone decode old journal records without recompiling. At startup Prahari compares it with a fresh compilation: a rule set whose features would now be numbered differently is not used. |
| `language_version` | The rule-language version the rules were compiled with ([04 Rule language spec](04-rule-language-spec.md) §15). Shown as `languageVersion` in the API. |
| `note` | Optional publish message (the API's `comment`). |

**Rollback creates a new version.** Rolling back to version 7 inserts a new row (say version 12) with the same rules and config as 7, and `rollback_of = 7`. Versions only ever go up, so "which rule set was active at time T?" is always "the newest row published before T".

#### `rule_set_rules`: which rule versions are in each rule set

| Column | Meaning |
|---|---|
| `rule_set_version` | The rule set. |
| `position` | The rule's index inside this rule set, with all its rules sorted by ID: 0, 1, 2… The journal stores this small number for reasons and shadow matches. |
| `rule_version_id` | The exact rule version included. |
| `mode` | `SHADOW` or `LIVE`: the rule's mode at publish time, which says how it runs in this rule set. |

Only rules whose current mode is `SHADOW` or `LIVE` are copied here at publish. The `CHECK` on `mode` makes sure nothing else gets in.

#### `profile_loads`: one row per nightly profile load

Profiles are refreshed in whole batches. Each batch is one **profile version**.

| Column | Meaning |
|---|---|
| `profile_version` | Version number. Recorded with every decision (FR-24). |
| `status` | `WRITING` (rows still being inserted), `READY` (complete, can be loaded), `ACTIVE` (the one Prahari is using), `RETIRED` (used before), `FAILED`. |
| `source` | Who wrote it: the simulator (FR-50) or a nightly batch job. |
| `as_of_date` | The day the facts describe. |
| `user_count`, `payee_count` | How many rows were written. Prahari checks it loaded exactly this many (§4.7). |
| `created_at`, `ready_at`, `activated_at` | When each step happened. |
| `error_message` | Why a load failed. |

At startup Prahari loads the `ACTIVE` version, even if a newer one is `READY`: only a reload switches. If there never was an active one, it takes the newest `READY`.

**How a new version arrives:** the writer inserts a `profile_loads` row with status `WRITING`, bulk-inserts all profile rows with that version, then sets `READY` and the row counts in one transaction. Prahari never loads a `WRITING` version, so it never sees half a batch.

#### `profiles_user` and `profiles_payee`: the facts themselves

One row per user (or payee) per profile version. The columns match the profile fields in the [rule language spec](04-rule-language-spec.md) §7.2 exactly. That spec is authoritative: if it changes, a new migration updates these tables. Money columns carry the `_paise` suffix (§2.1); the rule field `profile.user.avg_amount_30d` reads `avg_amount_30d_paise`.

| Column (user) | Rule field | Meaning |
|---|---|---|
| (row found) | `profile.user.exists` | True when the user has a row in the active version. |
| `account_age_days` | `profile.user.account_age_days` | Days since the account was created, as of the profile's `as_of_date`. |
| `txn_count_30d` | `profile.user.txn_count_30d` | Payments in the last 30 days. |
| `avg_amount_30d_paise`, `max_amount_30d_paise` | `profile.user.avg_amount_30d`, `profile.user.max_amount_30d` | Average and largest payment in the last 30 days. "Is this amount far above normal?" uses these. |

| Column (payee) | Rule field | Meaning |
|---|---|---|
| (row found) | `profile.payee.exists` | True when the payee has a row in the active version. |
| `account_age_days` | `profile.payee.account_age_days` | Days since the payee's account was created. Mule accounts are often new. |
| `distinct_payers_30d` | `profile.payee.distinct_payers_30d` | Different people who paid this payee in 30 days. |
| `is_merchant` | `profile.payee.is_merchant` | A registered merchant, not a person. |

"Is this a new device or payee?" is not a profile question: the caller sends `device_is_new` and `payee_is_new` with each request ([05 API spec](05-api-spec.md) §2.2). The merchant category also travels in the request.

**Keeping the last 7 versions.** After a new version becomes `ACTIVE`, a clean-up step deletes `profile_loads` rows outside the 7 newest versions. `ON DELETE CASCADE` removes their profile rows automatically. Seven versions match the 7-day journal retention: a back-test over any retained day can still find that day's profile version. The `ACTIVE` version is never deleted.

```sql
DELETE FROM profile_loads
WHERE status <> 'ACTIVE'
  AND profile_version NOT IN (
      SELECT profile_version FROM profile_loads
      ORDER BY profile_version DESC
      LIMIT 7);
```

#### `backtest_jobs`

This table is also the job queue: the worker takes the oldest `QUEUED` row. So waiting jobs survive a restart.

| Column | Meaning |
|---|---|
| `status` | `QUEUED` → `RUNNING` → `SUCCEEDED` / `FAILED` / `CANCELLED`. |
| `range_from`, `range_to` | The time range to test, `[from, to)`. |
| `rules` | A copy of each rule: ID, version (null for an inline rule), checkpoint, condition, action. Rule versions never change, so a copy can't become wrong, and saved and inline rules stay in the order they were given. |
| `only_recorded_facts` | The job must fail rather than rebuild a counter. |
| `replay_mode` | How it was done: `FACTS` if everything the rules need was recorded live, otherwise `RECOMPUTE`. |
| `label_file` | Optional labels file name: a plain file name looked up in the configured labels folder (§7, [05 API spec](05-api-spec.md) B1). The labels are read only for the report; they never enter the engine or the journal. |
| `progress_pct`, `records_read` | Progress, saved about once a second. The same statement tells the worker whether the job was cancelled. |
| `result` | All numbers and warnings. One JSON document, because it is only ever written and read as a whole. |
| `error_message`, timestamps, `requested_by` | The usual. |

The first migration had other columns and a table `backtest_results`. `V2__backtests.sql` replaced them before anything used them.

### 2.4 Indexes and why

The rule and rule-set tables hold hundreds of rows, not millions. Their indexes exist mainly to **enforce correctness** (no duplicates). The profile tables are the only big ones (about 2 million rows across 7 versions).

| Index | Type | Why |
|---|---|---|
| `rules` primary key `rule_id` | Unique | One row per rule name. |
| `rule_versions (rule_id, version_no)` | Unique | No two versions of a rule share a number. Also answers "latest version of rule X" by reading the index backwards. |
| `rule_mode_changes_by_rule` | Normal | Answers "current mode of rule X" (newest row) and lists its mode history. |
| `rule_set_rules` primary key `(rule_set_version, position)` | Unique | Loads one rule set's rules in order. |
| `rule_set_rules (rule_set_version, rule_version_id)` | Unique | The same rule version can't appear twice in one rule set. |
| `rule_set_rules_by_rule_version` | Normal | Answers "which rule sets included this rule version?" for rule history. |
| `profile_loads_one_active` | Partial unique | A trick: an index on the constant `true`, only over `ACTIVE` rows. A second `ACTIVE` row would break uniqueness, so Postgres itself guarantees at most one. |
| `profiles_user` primary key `(profile_version, user_id)` | Unique | **Column order matters.** `profile_version` comes first because the big query is "load every row of version K". With this order, all rows of one version sit together in the index. |
| `profiles_payee` primary key `(profile_version, payee_id)` | Unique | Same reason. |
| `backtest_jobs_pending` | Partial | Tiny index holding only waiting or running jobs. The worker's "next job?" query never scans finished jobs. |
| `backtest_jobs_recent` | Normal | Listing jobs newest first in the admin API. |

### 2.5 The important queries

| When | Query (simplified) |
|---|---|
| **Startup: load the rule sets** | Every row of `rule_sets`, oldest first, each with its `rule_set_rules` joined to `rule_versions`. The last one becomes active. Recovery needs the older ones, because the journal refers to them. If there is none at all, this is the first start: Prahari publishes an empty rule set as version 1. |
| **Publish** | Take the publish lock, a lock inside the process. Read every rule's latest version and current mode in one statement; keep `SHADOW` and `LIVE`; compile all of them in Java. If all compile, insert the `rule_sets` row and its `rule_set_rules` rows in one transaction, commit, swap the in-memory rule set, and only then release the lock. If anything fails, nothing changes (FR-33). A lock in Postgres would end with the commit, *before* the swap, so two publishes could swap in the wrong order. |
| **Startup: load profiles** | `SELECT ... FROM profiles_user WHERE profile_version = :active` streamed with a cursor (fetch size 10,000) so 200,000 rows never sit in one giant result list. Same for payees. |
| **Reload profiles** | Same query for the newest `READY` version, then mark it `ACTIVE` and the old one `RETIRED` (§4.7). |
| **Back-test worker** | `SELECT ... FROM backtest_jobs WHERE status = 'QUEUED' ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED`. |

### 2.6 Prahari V2 additions

**The blocklist** (FR-54) came with the outcome feed, in `V3__blocklist.sql`. (Remember: Flyway's "V3" is just migration number 3.)

```sql
CREATE TABLE blocklist_entries (
    entry_id   BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kind       TEXT        NOT NULL CHECK (kind IN ('DEVICE', 'PAYEE')),
    entity_id  TEXT        NOT NULL,
    request_id TEXT        NOT NULL,   -- the payment that was a fraud
    added_at   TIMESTAMPTZ NOT NULL,
    removed_at TIMESTAMPTZ,
    removed_by TEXT,                   -- name of the API key
    CHECK ((removed_at IS NULL) = (removed_by IS NULL)),
    CHECK (removed_at >= added_at),
    UNIQUE (kind, entity_id, request_id)
);

CREATE UNIQUE INDEX blocklist_one_active ON blocklist_entries (kind, entity_id) WHERE removed_at IS NULL;
```

- **Postgres has the truth, memory has a copy.** Prahari loads the list at the start and keeps it in a map. Every change goes to Postgres first, then to the map. A decision only looks into the map.
- **Rows are never deleted.** A removed entry gets a `removed_at`. A back-test over last week asks who was on the list *at that time*, so it needs the old entries too.
- **`UNIQUE (kind, entity_id, request_id)`** makes adding safe to repeat. After a crash, the feed may bring the same outcome again. If an analyst has removed the entry since, it must not come back.
- **`blocklist_one_active`** allows one active entry per device or payee. A second confirmed fraud changes nothing while the first entry is active.

`V4__rollout.sql` adds gradual rollout (FR-36). A rollout change is a rule change, so it is a new rule version, and a rule set always knows whom each rule was live for:

```sql
ALTER TABLE rule_versions
    ADD COLUMN rollout_percent SMALLINT NOT NULL DEFAULT 100 CHECK (rollout_percent BETWEEN 0 AND 100),
    ADD COLUMN segment TEXT;  -- a condition over request fields, or NULL for all requests
```

`V5__backfill.sql` adds the backfill jobs (FR-37, [03](03-design-doc.md) §14.4):

```sql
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
```

- **The table is the queue,** as for back-tests. At most 10 jobs wait; the next request gets `429 JOB_QUEUE_FULL`.
- **`counters`** is a copy of what the job fills, for example `[{"entity":"PAYEE","kind":"DISTINCT","window":"ONE_HOUR","event":"PAYMENT"}]`. The rule may change later.
- **"Is this counter filled?"** means: is there a job that `SUCCEEDED` with this counter (`counters @> …`) after the shards began to keep it? So finished jobs are never deleted.
- **A `RUNNING` job goes back to `QUEUED` at the next start.** Doing part of it again changes nothing.

**Designed, but not built:** the rule assistant ([plan](13-implementation-plan.md) §2).

```sql
-- Who wrote a rule (FR-59): the API's "source" field
ALTER TABLE rule_versions
    ADD COLUMN origin TEXT NOT NULL DEFAULT 'HUMAN' CHECK (origin IN ('HUMAN', 'ASSISTANT'));

-- LLM rule assistant log (FR-58 to FR-60): every prompt and answer, for debugging and evals.
CREATE TABLE rule_assist_requests (
    assist_id        BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    prompt_text      TEXT        NOT NULL,
    model_name       TEXT        NOT NULL,
    raw_response     TEXT,
    compile_ok       BOOLEAN     NOT NULL,
    compile_error    TEXT,
    attempts         SMALLINT    NOT NULL,
    rule_version_id  BIGINT      REFERENCES rule_versions (rule_version_id),
    requested_by     TEXT        NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

---

## 3. The journal

The journal is Prahari's diary. Every decision, with everything it saw, is appended to it. It is used for back-testing, for the determinism checks, and for rebuilding counters after a crash ([03 Design doc](03-design-doc.md) §9).

### 3.1 Files and naming

```
data/
└── journal/
    ├── journal-2026-12-24T09.seg
    ├── journal-2026-12-24T10.seg
    ├── journal-2026-12-24T10.r1.seg    ← Prahari restarted during the 10:00 hour
    └── journal-2026-12-24T11.seg
```

- **One segment file per UTC hour.** The hour comes from the receive time of the records, which never goes backwards (see [07 Failure modes](07-failure-modes.md), clock section). So file names never go backwards either.
- **A new boot always starts a new file.** If Prahari restarts during the 10:00 hour, the new process writes `journal-2026-12-24T10.r1.seg` (then `.r2`, and so on). It never appends to a file a previous process was writing. This keeps "the half-written end of a crashed file" easy to find (§3.9).
- **Reading order** is by name: hour first, then restart suffix. That is the same as time order.
- **Don't put the data directory in a cloud-synced folder** such as OneDrive or Dropbox. Sync tools lock and re-write files, which makes fsync slow and can corrupt segments. The data directory is set with `prahari.data-dir` (default `./data`).

### 3.2 Encoding: a hand-written binary layout

We had to choose how to turn a decision record into bytes. The two real options:

| | **Hand-written binary layout** (chosen) | **Protocol Buffers** |
|---|---|---|
| How it works | We write each field at a known position with `ByteBuffer.putLong(...)` and friends. | Define a `.proto` message; generated code encodes it. |
| Speed and garbage | Writes straight into one reused buffer. A few small objects per record, on the journal thread only. | The generated Java classes create objects for each message. |
| Reading only some fields | Easy. The fixed part has known offsets, so a reader can check the receive time and skip the rest. | Must decode the message to find a field. |
| Changing the format later | Manual. We follow two rules (below). | Built in. Fields can be added freely. |
| Learning value | High. You see every byte. | Lower; the library hides it. |
| Tools | We write a small command, `journalInspect`. | `protoc --decode` works out of the box. |

**Why we chose the hand-written layout:** the journal is the most important file Prahari writes, and it is written thousands of times a second. A simple layout we fully understand is fast and is easy to explain in an interview byte by byte. Protobuf still runs the gRPC API, where its strengths matter more ([ADR-008](adr/ADR-008-grpc-for-decisions.md)).

**The two rules that make the format safe to change:**

1. **Every payload starts with a `payloadVersion` byte.** A reader that sees a version it doesn't know stops with a clear error instead of guessing.
2. **New fields are only ever added at the end of a payload.** The record length tells the reader where the record ends. An older reader reads the fields it knows and skips the extra bytes. A change that can't follow this rule bumps the file's `formatVersion` instead.

**Byte order: little-endian.** Every multi-byte number is written lowest byte first. Laptops and servers (x86-64 and ARM) are little-endian, so no byte swapping is needed. Java's `ByteBuffer` defaults to *big*-endian, so the code must call `buffer.order(ByteOrder.LITTLE_ENDIAN)` everywhere. Forgetting this is a classic bug, and a unit test checks a known record byte by byte.

**Basic types used below:**

| Name | Size | Meaning |
|---|---|---|
| `u8`, `u16`, `u32` | 1, 2, 4 bytes | Unsigned whole numbers. |
| `i64` | 8 bytes | Signed 64-bit number (Java `long`). |
| `str16` | 2 + n bytes | A `u16` byte count, then n bytes of UTF-8 text. The engine rejects texts over 256 characters (the API's limits are tighter), so every request fits in one record. |
| Time | `i64` | Microseconds since 1970-01-01 UTC ("epoch micros"). |
| Money | `i64` | Paise. |

### 3.3 File header (64 bytes)

Every segment starts with a fixed 64-byte header.

| Offset | Field | Type | Value / meaning |
|---|---|---|---|
| 0 | `magic` | 4 bytes | ASCII `PRHJ` (`50 52 48 4A`). "This is a Prahari journal." Anything else: not our file. |
| 4 | `formatVersion` | `u16` | `1`. Bumped only for changes the "add at the end" rule can't handle. |
| 6 | `headerLength` | `u16` | `64`. Lets a future version grow the header. |
| 8 | `segmentStartMicros` | `i64` | Start of the hour this file covers (for example 10:00:00 UTC). |
| 16 | `createdAtMicros` | `i64` | When the file was actually created (may be mid-hour after a restart). |
| 24 | `bootId` | `i64` | A number that identifies this run of the process (the receive-clock time at startup). All files from one run share it. |
| 32 | `shardCount` | `u16` | Number of shards (N) this run used. Recompute needs it ([03 Design doc](03-design-doc.md) §8, "changing the shard count"). |
| 34 | reserved | 26 bytes | Zeros. Room for future fields. |
| 60 | `headerCrc` | `u32` | CRC32C of bytes 0 to 59. |

### 3.4 Record framing

After the header, the file is a sequence of records. Every record, of every type, has the same frame:

```
┌──────────────┬───────────┬──────────────────────────┬──────────────┐
│ length (u32) │ type (u8) │ payload (length-1 bytes) │ crc (u32)    │
└──────────────┴───────────┴──────────────────────────┴──────────────┘
  4 bytes        1 byte      variable                   4 bytes
```

| Field | Meaning |
|---|---|
| `length` | Number of bytes in `type` + `payload`. Does not count itself or the CRC. Must be between 1 and 65,536. |
| `type` | `1` = `DECISION` (V1). V2 adds `2` = `OUTCOME`, `4` = `BACKFILL` and `6` = `PAYEE_MERGE` (§3.7). `3` and `5` were planned for the blocklist and snapshots and are not used. **`0` is never valid**, so a run of zero bytes is always detected as "not a record". |
| `payload` | The record's content, described below. |
| `crc` | CRC32C over `length` + `type` + `payload`. Java has it built in (`java.util.zip.CRC32C`), and modern CPUs compute it in hardware. Covering `length` too means a damaged length is caught. |

Total bytes on disk per record = `length + 8`.

### 3.5 The `DECISION` payload, field by field

A `DECISION` record holds everything needed to (a) explain the decision, (b) re-run the rules on the same facts (facts replay, FR-40), and (c) rebuild the counters in the exact order they were updated (recompute, FR-41). It is written for every decision, including fallbacks (FR-38). The one exception is an overload fallback given because the journal queue had no free slot: that request touched no counter, so there is nothing to replay; it is counted in metrics only ([03 Design doc](03-design-doc.md) §11).

**Fixed part (61 bytes, always the same positions):**

| Offset | Field | Type | Meaning |
|---|---|---|---|
| 0 | `payloadVersion` | `u8` | `1`. |
| 1 | `flags` | `u8` | Bit 0 `RULE_ERROR`: a rule threw during evaluation. Bit 1 `COUNTER_UNTRACKED`: a key hit the per-shard key cap ([07](07-failure-modes.md)). Bit 2 `SHARD_SEQ_UNKNOWN`: a shard thread died before replying, so its `shardSeq` is unknown ([07](07-failure-modes.md) FM-SHD-1). Bit 3 `DEVICE_IS_NEW` and bit 4 `PAYEE_IS_NEW`: the request's two caller flags ([05 API spec](05-api-spec.md) §2.2). Bits 5 to 7: zero, reserved. |
| 2 | `globalSeq` | `i64` | The global sequence number from step 3 of the decision flow. The **decision ID** returned to the caller is this number as text (for example `d-1766570400000123`). Each boot starts the sequence at max(last journal `globalSeq` + 1, current time in microseconds), so IDs never repeat across restarts. |
| 10 | `receiveTimeMicros` | `i64` | The receive time. **This is the event's timestamp for every counter**, so replay uses exactly this value ([03 Design doc](03-design-doc.md) §3, step 3). |
| 18 | `checkpoint` | `u8` | `1` = `PAYMENT`, `2` = `ADD_PAYEE`. |
| 19 | `amountPaise` | `i64` | Payment amount. `0` for `ADD_PAYEE`. |
| 27 | `requestFingerprint` | `i64` | 64-bit hash of the request's meaningful fields. Used to spot "same `requestId`, different payload", including after a restart (§5). |
| 35 | `ruleSetVersion` | `i64` | Rule set used (FR-4). |
| 43 | `profileVersion` | `i64` | Profile version used (FR-24). |
| 51 | `action` | `u8` | `1` `ALLOW`, `2` `CHALLENGE`, `3` `REVIEW`, `4` `BLOCK`. |
| 52 | `fallbackKind` | `u8` | `0` none, `1` `FALLBACK_TIMEOUT`, `2` `FALLBACK_OVERLOAD` (FR-7 to FR-9). |
| 53 | `latencyMicros` | `u32` | Time from receive to reply. |
| 57 | `gatherMicros` | `u32` | Part of that time spent waiting for shards. |

**Variable part (in this order, immediately after):**

| # | Field | Encoding | Meaning |
|---|---|---|---|
| 1 | `requestId` | `str16` | The caller's ID for this request. |
| 2 | `userId` | `str16` | Payer. |
| 3 | `payeeId` | `str16` | Payee. |
| 4 | `deviceId` | `str16` | Device. |
| 5 | `merchantCategory` | `str16` | Empty if not given. |
| 6 | `shardTouches` | `u8` count, then per touch: `shardId u16`, `shardSeq i64`, `keyCount u8`, then per key: `entityType u8` + `keyHash i64` | **The list of `(shardId, shardSeq)` pairs** (§8 of the design doc), plus the exact keys updated in that shard. The record is written only after **every** shard that accepted a message has replied, even if the caller already got a fallback ([03 Design doc](03-design-doc.md) §3 step 10). `shardSeq = -1` is used only when a shard thread died before replying (flag bit 2 is then set). For an overload fallback, only shards that actually accepted the message are listed. |
| 7 | `facts` | `u16` count, then per fact: `featureId u16`, `valueType u8`, value | Every counter and profile field that rules at this checkpoint read. Request fields are already above. Empty for a fallback, because no rule ran. `featureId` is the position in the rule set's `feature_table`. |
| 8 | `reasons` | `u16` count, then `rulePosition u16` each | Live rules that matched (FR-2). Position = index in `rule_set_rules`. |
| 9 | `shadowMatches` | `u16` count, then `rulePosition u16` each | Shadow rules that matched (FR-6). |
| 10 | `clientTimeMicros` | `i64` | The caller's `client_time`, or `0` if not sent. Debugging only; never used for counters. |
| 11 | `metadata` | `u8` count, then per entry: key `str16` + value `str16` | The caller's free-form tags (at most 16). Journaled but never visible to rules ([05 API spec](05-api-spec.md) §2.1). |
| — | (future fields) | | Added here, at the end, only. |

**Entity types:** `1` USER, `2` DEVICE, `3` PAYEE, `4` PAIR (user→payee).

**Fact value types:**

| `valueType` | Value encoding | Example |
|---|---|---|
| `1` LONG | `i64` | `count(user,1h) = 4` |
| `2` BOOL | `u8` (0 or 1) | `profile.payee.is_merchant = true` |
| `3` STRING | `str16` | Reserved: no V1 feature outside the request fields is a string. |
| `4` DISTINCT | `i64` value + `u8` saturated flag | `distinct_payers(payee,1h) = 37, not saturated` |

If the top bit of `valueType` is set (`0x80`), the value was a **default** because the profile was missing (FR-25). The default value itself is still written, so replay never has to guess.

**What a shard touch means for recompute.** Each touch says "in shard 3, as its event number 88,412, the keys `USER:U123` and `PAIR:U123→P9` were read and then updated with this event". The event itself (amount, payer, checkpoint, receive time) comes from the fixed part. Which counters were updated comes from the rule set (§4.4). With these three things, recompute can repeat exactly what the shard did.

**Key hashes must never change.** Hashes are stored in the journal and in snapshots, so the hash function is part of the file format. Prahari uses 64-bit XXH3 with seed 0 over `entityType` byte + UTF-8 ID bytes (a pair key is `userId`, a zero byte, then `payeeId`). Never `String.hashCode()`, and never a random seed. The shard is `Long.remainderUnsigned(hash, N)`: plain `hash % N` gives negative numbers for half of all hashes, a common bug.

### 3.6 Record size and disk use

A typical `DECISION` record: 61 fixed bytes, about 90 bytes of IDs, 4 shard touches (about 80 bytes), about 15 facts (about 170 bytes), a few reasons, plus 8 bytes of framing. **About 400 bytes per decision.**

| Sustained rate | Records per day | Disk per day | Disk for 7 days | Read rate needed to recover 24 h in 60 s |
|---|---|---|---|---|
| ~58 /s (**NFR-8 reference**) | 5 million | 2 GB | 14 GB | 83,000 records/s (33 MB/s) |
| 100 /s | 8.6 million | 3.5 GB | 24 GB | 144,000 records/s (58 MB/s) |
| 1,000 /s | 86 million | 35 GB | 242 GB | 1.4 million records/s (576 MB/s): not expected without V2 snapshots |
| 5,000 /s | 432 million | 173 GB | 1.2 TB | not realistic: use V2 snapshots |

What this table teaches:

- The **benchmark rate (5,000/s) is for short runs**, minutes to an hour, not for a week.
- For long simulator runs, keep the rate modest or lower `prahari.journal.retention` (default `7d`).
- NFR-8 is defined as recovering a 24-hour journal of **5 million decisions** in under 60 s. Sustained 1,000/s for a day (~86 million records) is a benchmark load, not the recovery reference. Recovering from that much journal quickly is exactly the problem V2 snapshots solve (NFR-9). These numbers are estimates; [09 Benchmark plan](09-benchmark-plan.md) records the measured ones.

### 3.7 V2 record types

All use the same frame (§3.4). Every type begins like a `DECISION`: `payloadVersion u8`, `flags u8`, `globalSeq i64`, `receiveTimeMicros i64`. So the reader can skip by time without knowing the type.

| Type | When it is written | Payload fields after `receiveTimeMicros` |
|---|---|---|
| `2` **OUTCOME** | An outcome of the feed was counted (FR-52, FR-53, FR-55). | `ruleSetVersion i64`, `eventTimeMicros i64` (when it happened), `outcomeType u8` (`3` `SUCCESS`, `4` `FAILED`, `5` `CHARGEBACK`, `6` `FRAUD_CONFIRMED`), `amountPaise i64`, `kafkaPartition u16`, `kafkaOffset i64`, `requestId str16`, `userId str16`, `payeeId str16`, `deviceId str16` (empty if unknown), then `shardTouches` as in `DECISION`. |
| `4` **BACKFILL** | One key was given the values that a new counter had missed (FR-37, [03](03-design-doc.md) §14.4). | `ruleSetVersion i64`; the counter: `entityType u8`, `kind u8` (`0` count, `1` sum, `2` distinct payers), `window u8` (`0` for `1m`, `1` for `1h`, `2` for `24h`), `eventType u8` (as in `PAYEE_MERGE`); `keyHash i64`, `newestMicros i64` (the newest event of the key), `cellCount u16` (at most 500), per cell `bucket i64` and `value i64` (the number, the sum, or the hash of one payer), then `shardTouches` with exactly one shard and one key. |
| `6` **PAYEE_MERGE** | One part of a split payee was told what the other parts have counted (FR-57, [03](03-design-doc.md) §14.2). | `ruleSetVersion i64`, `eventTimeMicros i64` (of the newest of these payments), `eventType u8` (`1` and `2` as in `checkpoint`, `3` to `5` as in `outcomeType`), `count i64`, `amountPaise i64`, then `shardTouches` with exactly one shard and one key. |

**Example.** The payload of a chargeback of ₹50.00 from `U1` to `P9`, heard one second and one microsecond after it happened, at place 2^40 of partition 3:

```
01                 payloadVersion
00                 flags (bit 2: a shard number is unknown)
0a00000000000000   globalSeq 10
0160acea2a460600   receiveTimeMicros 1766000000000001
0700000000000000   ruleSetVersion 7
c01d9dea2a460600   eventTimeMicros 1765999999000000
05                 CHARGEBACK
8813000000000000   amountPaise 5000
0300               kafkaPartition 3
0000000000010000   kafkaOffset 2^40
0200 7231          requestId "r1"
0200 5531          userId "U1"
0200 5039          payeeId "P9"
0000               deviceId ""
01                 one shard:
0200               shardId 2
6300000000000000   shardSeq 99
01                 one key:
03                 PAYEE
0100000000000000   keyHash 1
```

Notes:

- **A split payee's key.** In a `DECISION` of a split payee, the payee key in `shardTouches` is the hash of one part, not of the payee: over a type byte of its own, the ID, the number of the part (`i32`), and an `i32` that is raised from 0 until the hash falls on the shard with the part's number. That is how a replay knows that the payers were not counted.
- **Outcomes go through the shards**, just like decisions. That gives them shard sequence numbers, so recompute repeats them at exactly the same place between the decisions ([03 Design doc](03-design-doc.md) §14.3).
- **Too old is visible, not marked.** An outcome that no window could take has a shard touch without keys. It is in the journal because its place in the feed must be.
- **The place in the feed comes from the journal.** After a restart, Prahari goes on behind the highest `kafkaOffset` of each partition, not where Kafka thinks it was. Counting an outcome and noting its place are one record, so a crash loses both or neither. Snapshots hold the places too (§6.2).
- **No record for the blocklist.** The first plan had `3` = `BLOCKLIST_CHANGE`, with a flag on the key inside its shard. But a decision writes down which facts it used, `payee.blocklisted` among them, like it does for profiles. That is all a replay needs, so the list can live in Postgres and in a simple map. The number 3 stays unused.
- **Backfill and recompute.** A `BACKFILL` record holds the values, not a hint how to compute them. So a recompute repeats it like any other event, even if the journal files that the values came from are deleted by then.

### 3.8 Retention

- The journal writer sweeps each time it starts a new file, so about once an hour. It deletes segments whose hour ended more than **7 days** ago (`prahari.journal.retention`).
- While a back-test runs, the sweeper deletes nothing from 24 hours before its range onwards, not even when the disk is nearly full.
- **Low-disk emergency mode:** if free disk space drops below a threshold (default 10% or 5 GB, whichever is larger), the sweeper deletes the oldest segments early, but **never anything from the last 48 hours**. Recovery needs 24 hours; the extra 24 hours are a safety margin. This trades back-test history for keeping the journal alive. See [07 Failure modes](07-failure-modes.md).
- If a back-test must rebuild a counter and its warm-up start is older than the oldest remaining segment, the job still runs, and its result carries a `COUNTERS_NOT_WARM` warning ([05 API spec](05-api-spec.md) B1).
- **A full disk never blocks decisions and never silently drops records.** If writes fail, the writer keeps retrying, its bounded queue fills, and new requests get `FALLBACK_OVERLOAD` before any counter is touched ([03 Design doc](03-design-doc.md) §11, [07 Failure modes](07-failure-modes.md) FM-JRN-1).

### 3.9 Reading the journal: torn writes vs real corruption (FR-39)

Two different things can produce a bad record:

- **A torn write** is normal after a crash. The process died while writing the last few records, so the end of its last file is half-written. Those decisions were never durable (NFR-5 allows this). The reader should quietly stop there.
- **Corruption** is not normal. A bad record sits *in the middle* of a file, with good records after it. Something damaged the disk or file. The reader must shout about it.

**How the reader tells them apart:**

A segment is the **last segment of its boot** if the next segment (by name) has a different `bootId` in its header, or there is no next segment. Only the last segment of a boot can have a torn tail, because a new boot always writes a new file (§3.1).

```
for each segment, in name order:
    check header: magic, formatVersion, headerCrc
        bad header, file shorter than 64 bytes, last of its boot → torn (file barely created); skip it
        bad header otherwise                                     → CORRUPTION
    pos = 64
    loop:
        if no bytes remain                    → clean end of segment
        read length; check 1 ≤ length ≤ 65,536 and that the whole record fits in the file
        check type is known; compute CRC and compare
        if all good → hand the record on; pos += length + 8; continue
        otherwise   → BAD RECORD at pos:
            scan forward byte by byte for any position that parses as a valid record
            (plausible length, known type, matching CRC)
            if none found AND this is the last segment of its boot:
                → TORN TAIL. Stop reading this segment. Log INFO, count it.
            else:
                → CORRUPTION. Log ERROR with file name and byte offset, count it,
                  count the skipped bytes, continue from the next valid record.
```

| Situation | Reader does | Metric |
|---|---|---|
| Bad bytes at the end of a boot's last segment, nothing valid after | Stop quietly | `prahari_journal_corrupt_records_total{kind="torn_tail"}` |
| Bad bytes with a valid record after them, or in an earlier segment | Skip to the next valid record, log ERROR | `prahari_journal_corrupt_records_total{kind="mid_file"}`, `prahari_journal_skipped_bytes_total` |
| Unknown `payloadVersion` or `formatVersion` | Stop with a clear error (this build is too old for this file) | none: startup fails |

The forward scan checks a CRC at many positions, but it runs only when something is already wrong, so its cost doesn't matter. The chance of random bytes passing a 32-bit CRC, a length check *and* a type check is about one in billions per position.

**After a power cut, a torn end can look like corruption.** The operating system may have saved a later part of the last batch but not an earlier part. The reader then finds a valid record after a bad one and reports corruption. Nothing durable was lost, but the report can't know that, so check whether the machine lost power first. Killing the process can't cause this.

After corruption, recompute can't be exact for the affected shards. The skipped records show up as gaps in shard sequence numbers (next section), and those gaps are reported.

### 3.10 Recompute: rebuilding per-shard streams in `shardSeq` order

The design doc's key idea (§8): each shard's state depends only on its own events, in its own order. So recompute must replay **each shard's events in `shardSeq` order**.

**The difficulty:** journal records are not in `shardSeq` order. A record is written when its decision finishes. Request A may get shard 3's event number 100, but finish after request B, which got number 101, because A also waited for a slower shard. So in the file, B's record can come before A's. The disorder is usually small: a record is written once every shard it touched has replied, normally well within the time limit (20 ms by default). There is no "grace period": the record waits for the late reply instead. Only a slow or stuck shard delays records longer, and a shard stuck for more than 10 s is declared dead and the process restarts ([07 Failure modes](07-failure-modes.md) FM-SHD-2). So the **reorder horizon** is **15 s**: longer than that limit.

**Chosen approach: a reorder buffer per shard.** (A full sort would also work, but it needs all records in memory or a temporary file. The disorder is small, so a buffer is enough.)

```mermaid
flowchart LR
    R[Journal reader<br/>records in file order] --> SPLIT[Split each record<br/>into shard events]
    SPLIT --> B0[Shard 0 buffer]
    SPLIT --> B1[Shard 1 buffer]
    SPLIT --> BN[Shard N-1 buffer]
    B0 -- "in shardSeq order" --> A0[Apply to shard 0 state]
    B1 -- "in shardSeq order" --> A1[Apply to shard 1 state]
    BN -- "in shardSeq order" --> AN[Apply to shard N-1 state]
```

How it works:

1. **Split.** For each record, create one small "shard event" per shard touch: `(shardSeq, keys, amount, payer hash, checkpoint, receive time, ruleSetVersion, globalSeq)`.
2. **Buffer.** Each shard has a buffer (a priority queue sorted by `shardSeq`, holding at most 131,072 events: enough for 15 s at 5,000 events per second per shard) and a number `nextExpected`.
3. **Apply in order.** Whenever the buffer holds `nextExpected`, apply it, add one to `nextExpected`, and repeat. Usually events arrive almost in order and the buffer holds only a handful.
4. **Start.** At the start of a boot, nothing is applied for the first 15 seconds (the reorder horizon) of records, because a shard's first event need not come first in the file. Then `nextExpected` is the number after the shard's last one in the boot before, or the smallest `shardSeq` seen if that is lower. (It can be lower: a restart reads only the last 24 hours, so a shard that was idle for longer starts again at 1.) Starting simply at the smallest number seen would be wrong: a crash can lose a shard's very *first* event of a boot, and that hole would go unnoticed. The simulation harness found this.
5. **Back-test facts.** When every shard touch of a request has been applied, the request's rebuilt counter values are complete, and its candidate rules can be evaluated. Requests are independent once their facts are complete, so evaluation order doesn't matter.

**When a `shardSeq` is missing (a gap):**

| Trigger | Meaning | What recompute does |
|---|---|---|
| End of a boot's segments, and `nextExpected` is still missing | Events lost in the crash window: applied in memory, never made durable (NFR-5) | Declare those numbers lost. Apply the remaining buffered events in order. Log WARN, count in `prahari_recompute_shard_gaps_total`. The remaining events of this shard in this boot are marked "after a gap" (see below). |
| The first event read of a shard, in the first boot read, does not have number 1 | The journal has older parts that were not read, or that retention deleted | Normal, no warning. Counters are exact once 26 hours of events have been read. |
| The reader has moved 15 seconds (the reorder horizon) of receive time past the oldest buffered event, and `nextExpected` still hasn't appeared | A record in the middle was lost (corruption skipped in §3.9) | Same: declare the gap, move on, log ERROR. |
| The buffer fills (131,072 events waiting) | Same as above, with a safety limit on memory | Same. |
| A shard touch has `shardSeq = -1` | That shard's thread died before replying; the process flushed the journal and restarted ([07 Failure modes](07-failure-modes.md) FM-SHD-1) | The event is not applied in this shard's stream. Count it in `prahari_recompute_unknown_seq_total`. This happens only around a shard death, never in normal runs. |

**Why crash-window gaps don't break exactness afterwards.** After a crash, live recovery itself rebuilt the counters *without* the lost events. Each shard then continued from the highest recovered `shardSeq` + 1. So every decision after the restart saw counters without the lost events. A later recompute also lacks them. **Every post-restart decision still matches exactly.**

**One exception, inside the crash window itself.** Say shard 3 applied event 100, then event 101. The record of 101 reached the disk, but the record of 100 did not, because its decision was still waiting for another shard. Decision 101 saw counters that included 100, and recompute cannot repeat that. So after a gap, the shard's remaining events of that boot are replayed but not expected to match, and a difference is reported as "after a loss", not as a bug. This affects at most the last few milliseconds before a crash.

**Gaps from corruption are different:** live counters included the event, but recompute can't. Affected keys read a little low for up to 24 hours. The determinism check reports those decisions as "after a journal gap" instead of failing silently.

**Boot boundaries.** All of one boot's events are applied before the next boot's. Each boot is replayed with the number of shards it had. If the next boot has another number, the finished counters are first moved, key by key, to the shard that now owns the key. Recovery does the same when the configured shard count changed.

Why not simply send old events to the new shards? Because shards switch counters at a publish independently (§4.4): shard 1 may have switched at its event 500 and shard 2 at its event 800. A new shard that gets keys from both can only switch once, so a new counter would count a few events too many or too few. Moving finished counters keeps every old shard's own switching point.

**The layout switch after a restart** also waits for the first message, exactly as after a publish. Switching during recovery would look harmless, but the journal can't show it: if a rule set drops a counter and the next one brings it back, a shard without messages in between never noticed, and must not notice on replay either.

**Known limit.** Recovery reads 24 hours, which is enough for every count and sum. A *saturated* 24-hour distinct counter is the exception: whether it was full a day ago depends on the day before that. After a restart such a counter can be more accurate than it was before, so a recompute over several days may differ from live there. The saturated flag already marks such values as a lower bound (FR-21).

**Counters that were never live** are built in a second stream ordered by `globalSeq`, using the same buffer idea. Gaps in `globalSeq` are normal (for example, the sequence jumps at each boot), so this stream only reorders within the 15-second reorder horizon and never reports gaps. The class is `NeverLiveCounters`, and reports must label its values "recomputed (not live)".

---

## 4. In-memory data structures

### 4.1 The counter store inside each shard

Each shard owns its keys. Inside, it keeps one **table per entity type** (user, device, payee, pair). Each table has:

- **A primitive hash map** from `keyHash` (`long`) to a slot number. "Primitive" means no `Long` or `String` objects: the map stores raw numbers in arrays (Agrona). It is split into 64 smaller maps by the first bits of the hash, so growing one of them is quick. Load factor 0.5.
- **Pages of 256 slots.** Each page has one array per item below, one entry per key, side by side ("column" layout):

| Array | Per slot | Meaning |
|---|---|---|
| `keyHash[]` | `long` | The key's hash (needed when evicting). |
| `lastEventMicros[]` | `long` | Receive time of the key's newest event. Divided by the bucket size it gives the newest bucket of each window. Also used by eviction. |
| One **counter column** per counter spec in use | 12 `long`s (96 bytes) | The 12-bucket ring for one counter, such as `count(user,1h)`. Stored as one `long[]` per page: slot `s` uses positions `12s` to `12s+11`. |
| One **distinct column** per distinct counter (payee only) | the payer set, 12 `int`s and 3 more numbers | See §4.3. |

The table also keeps `freeSlots`, a stack of slot numbers freed by eviction and reused for new keys.

A **counter spec** is one counter as the compiler names it: entity type + kind (count, sum, distinct) + window + **checkpoint**, for example "count of `PAYMENT` events per user over 1 hour". The checkpoint is part of the spec because a counter can be limited to one checkpoint ([04 Rule language spec](04-rule-language-spec.md) §7.3, [03 Design doc](03-design-doc.md) §7). So `count(user, 24h, ADD_PAYEE)` (payees added in 24 hours) and `count(user, 24h, PAYMENT)` are two separate columns.

**Why pages?** The first version had one big array per column and doubled all of them when a table was full. Under load that stopped the shard for 22 ms at 65,000 keys and for 145 ms at 262,000 keys, far longer than the time limit of 20 ms ([09](09-benchmark-plan.md) §7.3). With pages, a new key that finds no free slot adds one page of 256 slots, and nothing is ever copied. So no setting for the expected number of keys is needed.

### 4.2 Buckets and rollover

For a window with bucket size `b` (5 s, 5 min or 2 h), an event at time `t` belongs to absolute bucket `B = t / b`, stored at ring position `B mod 12`.

| Case | What the shard does |
|---|---|
| `B > head` (time moved forward) | Zero the ring positions for buckets `head+1 … B` (at most 12 of them), then set `head = B`. |
| `head − 12 < B ≤ head` (slightly late, still in the window) | Add to position `B mod 12` ([03 Design doc](03-design-doc.md) §7). |
| `B ≤ head − 12` (older than the whole window) | Drop it and count it in `prahari_counter_out_of_window_drops_total`. |

Reading a window "as of" the event's time is the sum of the buckets inside `(t − window, t]`. For an on-time event that's all 12 positions after rollover. All of this uses only the event's receive time, never the wall clock, so replay gives the same result.

### 4.3 Distinct sets

Each payee key has **one set of payer hashes per distinct counter**. Next to each payer stands the newest bucket that payer paid in. Here is how that fits the allocation-free rule:

- The set is an open-addressed `long[]` (a hash set stored in a plain array, no objects per entry): payer, bucket, payer, bucket, and so on, with a power of two of such cells, from 4 up to 16,384.
- **Counting is free.** For each of the 12 buckets the shard keeps the number of payers whose newest bucket it is, and the total of all 12. When a bucket leaves the window, exactly those payers are gone, so the shard subtracts one number. Reading the distinct count is reading the total.
- A payer that has left stays in the array until the array is two thirds full. Then the shard moves the payers that still count to an array that fits, larger or smaller, and forgets the rest.
- Arrays come from a **per-table pool**, one free list per size. An array goes back to the pool when it is replaced, when its key is evicted, or when no payer is left. In steady state, no new arrays are created. Only if there is no free array of a size does the shard allocate one, counted in `prahari_distinct_pool_misses_total`. The allocation test (NFR-7) runs in steady state after warm-up.
- **The cap (FR-21):** each key counts at most 10,000 different payers. A new payer past the cap is skipped, and `saturatedUntil` is set to the current bucket + 12. The counter reports `saturated = true` until that bucket has left the window. After that, nobody was skipped in any bucket of the window, so the count is honest again.

**Why not one set per bucket?** That was the first version: 12 small sets, and a read counted the payers in all of them together. With 9,000 payers one read took 106 µs, and a popular shop is read with every payment to it. Now it takes about 50 ns, with any number of payers ([09](09-benchmark-plan.md) §7.3). It also counted a payer who came back in another bucket twice towards the cap.

### 4.4 When a publish changes which counters are kept

Prahari keeps only counters some active rule uses (FR-19). So a publish can add or remove counter columns. Two things matter: a short pause, and exact replay.

1. **A short pause.** The shard only notes the new list of columns, which takes the same short time however many keys there are. Each page gets its new columns, and loses the old ones, when one of its 256 keys is used next. (The first version changed all keys at once, which took 9 ms, worst 21 ms, with 200,000 keys.) The memory of dropped columns is therefore freed little by little. A counter that is dropped and added again counts as a new one, also in pages that were not used in between.
2. **Exact replay.** Every shard message carries its request's rule-set version. When a shard sees a message whose version is **higher** than its current layout version, it switches before applying that message: it attaches the new columns (new counters start at zero, the "cold start" of design doc §10) and drops columns no longer needed. Messages carrying an older version don't change the layout. Such a request (one in flight during the publish) gets its counters by name, and a counter that was just dropped reads as 0. No rule in the new rule set uses that counter, so only a rule that has just been removed or changed can see the 0, for a few milliseconds.

The switch happens at a precise point in the shard's event order: the first event carrying the new version. That point is recorded in the journal (each record has `ruleSetVersion` and `shardSeq`), so recompute switches at exactly the same point. Removing a column and later adding it back starts it cold again, the same way in both.

### 4.5 Memory estimate for 200,000 users (NFR-6)

NFR-6 says heap use must stay under 2 GB with 200,000 active users. Here is the first estimate. It is a prediction to check, not a promise. The memory test in [08 Test plan](08-test-plan.md) measures the real number.

**Assumptions** (a typical rule set for the four fraud scenarios):

| Entity | Keys active in 24 h | Counters kept per key | Bytes per key |
|---|---|---|---|
| User | 200,000 | Payment count 1m / 1h / 24h, payment sum 1h / 24h, add-payee count 1h / 24h: 7 counters | 16 (hash, last event) + 7 × 96 = **688** |
| Device | 240,000 (1.2 per user) | Count 1h / 24h | 16 + 2 × 96 = **208** |
| Payee | 100,000 | Count 1h, sum 24h, distinct payers 1h | 16 + 2 × 96 + 68 (distinct column) = **276** |
| Pair (user→payee) | 600,000 (3 per user) | Count 24h, sum 24h | 16 + 2 × 96 = **208** |

Each key also costs about 48 bytes in the hash map (cells of 16 bytes, a quarter to half of them in use).

**Counter memory:**

| Item | Calculation | Memory |
|---|---|---|
| Users | 200,000 × (688 + 48) | 147 MB |
| Devices | 240,000 × (208 + 48) | 61 MB |
| Payees | 100,000 × (276 + 48) | 32 MB |
| Pairs | 600,000 × (208 + 48) | 154 MB |
| Payer sets, ordinary payees | 100,000 × 80 bytes | 8 MB |
| Payer sets, 100 saturated "mule-like" payees | 100 × 16,384 cells × 16 bytes | 26 MB |
| **Total** | | **~430 MB** |

**Whole heap:**

| Part | At 1,000 req/s | At 5,000 req/s | Notes |
|---|---|---|---|
| Counters | 430 MB | 430 MB | Above. Pages need no room to spare. |
| Idempotency cache | 150 MB | 750 MB | 10 minutes of requests × ~250 bytes each (§5). Grows with request rate, not users. |
| Profiles | 70 MB | 70 MB | ~35 MB steady; doubles briefly during a reload (old and new both in memory). |
| Journal writer queue | 39 MB | 39 MB | Worst case: 65,536 queued records × ~600 bytes. Only full if the disk stalls. |
| Back-test private counter store | 100 MB | 100 MB | Keeps only the counters candidate rules need (usually 1 to 3), not all of them. |
| gRPC, Spring, caches, everything else | 150 MB | 150 MB | Rough guess. |
| **Total** | **~0.94 GB** | **~1.54 GB** | |

What this tells us:

- **It fits under 2 GB, but at 5,000 req/s the margin is only about 460 MB.** The biggest single item at high rates is the idempotency cache, not the counters.
- **First lever if the test fails:** shrink idempotency entries (§5 lists how).
- **Snapshots** normally need a few 64 KB buffers on top. If the disk is slow, it can be the whole snapshot of one shard, a few dozen bytes per key. See §6.
- Run with `-Xmx3g`. A garbage collector needs free space to work well, so "heap use under 2 GB" means the **live data after a full GC** stays under 2 GB.

### 4.6 The eviction sweep (FR-20)

Keys with no activity for 26 hours of event time are removed so memory doesn't grow forever (FR-20).

- Each shard keeps a **cursor** into its slot arrays. Between messages, when its queue is empty (and once every 16 messages when it's busy), the shard checks the next 64 slots of each table.
- **Why every 16 messages:** that is 4 slots checked per message, and a message adds at most 1 new key per table. So the cursor laps the table 4 times faster than keys arrive. Even at 100% load with a brand-new key on every message, keys level off at about 4/3 of the keys active in the last 26 hours, instead of growing forever. An earlier draft said "every 1,000 messages"; at full load that checks only 0.064 slots per message and eviction falls behind (`ShardEvictionTest`).
- A slot is evicted when `shardNewestEventMicros − lastEventMicros[slot] > 26 hours`. That's 24 hours plus one 2-hour bucket, so every bucket of the key is already outside every window: the key's counters are all zero anyway.
- Eviction removes the key from the hash map, returns its distinct-set arrays to the pool, and pushes the slot number onto `freeSlots`.
- Time here is the **newest event time the shard has seen**, not the wall clock. If no traffic arrives, nothing is evicted, and that's fine: no traffic means no new keys either.

**Eviction never changes a counter value.** It only removes keys whose counters are all zero. So it doesn't matter, for replay, *when* the sweep ran. One honest exception: if a shard hits its hard key cap ([07 Failure modes](07-failure-modes.md)), whether a new key fits depends on whether the sweep has run yet. Decisions affected by the cap carry the `COUNTER_UNTRACKED` flag, and replay exactness is not claimed for them.

### 4.7 The profile store

- An immutable object holding: a primitive map `userIdHash → UserProfile`, another for payees, and the `profileVersion`.
- **Reload** (FR-22, FR-23): the admin request's thread streams version K from Postgres into a *new* object. It checks the row counts match `profile_loads.user_count` and `payee_count`. Only if everything succeeds is the version marked `ACTIVE` in Postgres and then the new object swapped in with one `AtomicReference.set()`. Any failure throws the half-built object away: decisions keep using the old one.
- Before starting, the reload checks that free heap is at least twice the size of the profiles it is about to load, at 256 bytes each. (Measured with 8-character IDs: 114 bytes each, 163 at the peak of a load.) Otherwise it refuses with a clear error instead of risking running out of memory.
- A missing profile returns a shared, immutable default object (FR-25).

---

## 5. The idempotency cache

What it holds ([03 Design doc](03-design-doc.md) §12):

| Part | Content |
|---|---|
| **Key** | `requestId` (the caller's `String`). |
| **Value** | A small entry: `requestFingerprint` (`long`) + `CompletableFuture<Decision>`. |
| **The decision inside** | `decisionId`, `action`, reason rule IDs, `ruleSetVersion`, fallback kind. Exactly what goes back to the caller. |
| **Expiry** | 10 minutes after insert (`expireAfterWrite`), FR-11. |
| **Safety size cap** | 5 million entries. Hitting it means idempotency could break, so it is counted (`prahari_idempotency_size_evictions_total`) and alerted on. It should never happen at planned rates. |

**The fingerprint.** A 64-bit XXH3 hash of the request's meaningful fields in a fixed order: `checkpoint`, `userId`, `payeeId`, `deviceId`, `amountPaise`, `merchantCategory`, `deviceIsNew`, `payeeIsNew`. These are exactly the fields the [API spec](05-api-spec.md) §2.5 compares; `client_time` and `metadata` are left out. A duplicate `requestId` whose fingerprint differs gets the "same key, different payload" error ([03 Design doc](03-design-doc.md) §12).

**Fallback decisions are cached too.** A retry of a request that got `FALLBACK_OVERLOAD` gets the same fallback back. Re-evaluating it could count the attempt twice in the shards that did accept the first one.

**Rebuild after restart (FR-13).** After recompute, recovery reads the `DECISION` records from the last 10 minutes of receive time and inserts completed entries (fingerprint + decision). The journal is the source of truth. Decisions lost in the crash window (at most ~5 ms) can't be rebuilt. A retry of one of those is evaluated again, which is the honest result of NFR-5.

**Size per entry**, roughly: cache bookkeeping ~64 bytes, the `requestId` string ~80 bytes, entry + future ~48 bytes, decision + reasons ~64 bytes: **about 250 bytes**. If the memory test (§4.5) shows this is too much, the first fixes are: once the decision is done, replace the future with a compact record of plain numbers, and store reasons as a `short[]` of rule positions.

---

## 6. V2 snapshots (FR-45, NFR-9)

A snapshot is a saved copy of one shard's counters at a known `shardSeq`, so recovery can start from it instead of replaying 24 hours ([03 Design doc](03-design-doc.md) §13).

### 6.1 How a snapshot is taken

A snapshot must show **one exact moment**: every event up to `shardSeq = S`, and none after it. Copying a whole shard takes long: tens of milliseconds, more than the time limit of a payment. So the shard copies in small steps, and still gets one exact moment. The trick is *copy before you change*, page by page:

1. Every 5 minutes (`prahari.snapshot-interval`), the **snapshot writer thread** asks one shard after the other for a snapshot.
2. Between two messages, the shard notes its current `shardSeq`. That is `S`. Nothing is copied yet.
3. From then on, the shard writes its counters page by page into 64 KB buffers. A page holds 256 keys. The shard does one page each time it has nothing else to do, and one page every 16 messages if it is always busy.
4. **If an event is about to change a page that is not copied yet, the shard copies that page first.** The same goes for keys that the sweep removes (§4.6). So every page is copied the way it was at `S`, however late its turn comes.
5. The writer thread writes the full buffers to a file and hands them back empty. Then it syncs and renames the file. Shards never do I/O.

No payment waits for more than a few pages. The longest time a shard was held up is `prahari_snapshot_pause_seconds` ([11 Observability](11-observability.md) §3.4).

- **The writer is slow:** the shard never waits for it. It takes new buffers, so in the worst case the whole snapshot of one shard (a few dozen bytes per key) is in memory for a moment.
- **A new rule set with other counters arrives:** the pages change their shape, so the shard gives the snapshot up. The writer asks again.
- **Nothing happened since the last snapshot:** the shard skips it.

*The first plan was to copy the whole shard at once, and a "fuzzy" copy with a sequence number per key as the way out if that took too long. Copying before changing needs no extra number per key, and recovery does not have to compare anything per key.*

### 6.2 File format

```
data/snapshots/shard-03/snap-0001766900000123-000000000088412.snap
                             (boot ID)        (shardSeq S)
```

`shardSeq` starts again with each start of the process, so the name needs the boot ID too.

| Part | Fields |
|---|---|
| **Header** | `magic` = `PRHS`, `formatVersion u16` (`2`; version 1 had no places in the outcome feed and is not used any more), `headerLength u16`, `shardId u16`, `shardCount u16`, `bootId i64`, `shardSeq i64` (last event included), `newestEventMicros i64`, `layoutRuleSetVersion i64`, the number of keys per entity type (`u32` each), then the list of counters: `u16` count and per counter entity, kind, window and event type (`u8` each), then the places in the outcome feed: `u16` count and per partition the offset of the last outcome that is counted (`i64`, -1 for none). Last `headerCrc u32`. |
| **Pages**, in any order | `entityType u8`, `keyCount u16`, then per key: `keyHash i64`, `lastEventMicros i64` and its counters in the order of the header. |
| **A count or sum** | `u16` with one bit per bucket that is not empty, then only those buckets (`i64` each). |
| **A distinct counter** | How many payers, then per payer its hash (`i64`) and the newest bucket it paid in, and how long the counter counts as saturated. |
| **Footer** | `bodyCrc u32` (CRC32C of everything after the header), then ASCII `END!`. |

Most buckets of most keys are empty. Leaving them out makes the file several times smaller than the memory it describes.

**Writing safely:** write to `snap-….snap.tmp`, fsync the file, rename it to its final name (a rename is atomic: other readers see the old state or the new file, never half), then fsync the directory so the rename itself survives a power cut. (Windows cannot sync a directory; there, a power cut may lose the newest name.) The 2 newest snapshots per shard are kept.

### 6.3 How recovery uses snapshots

```mermaid
flowchart TD
    A[Start recovery] --> B{"For every shard: a snapshot<br/>with valid header, checksums and END! ?"}
    B -- "one shard has none" --> F[Full replay of the last 24 h]
    B -- "one of each" --> C[Load them all<br/>each shard remembers its S]
    C --> D[Read the journal from<br/>the oldest snapshot minus 10 min 15 s]
    D --> E[Apply to each shard<br/>only its events after S, in order]
    E --> X{"Do snapshot and<br/>journal fit together?"}
    X -- "no: leave this snapshot out" --> B
    X -- yes --> G
    F --> G[Idempotency cache<br/>from the last 10 min]
    G --> H[Open the decision port]
```

- **All or nothing.** Reading the journal is what takes the time, and all shards share one journal. Without a snapshot of one shard, the whole day must be read anyway.
- **Where to start reading.** 10 minutes before the oldest snapshot, because the idempotency cache needs the answers of the last 10 minutes, and 15 seconds more, because records are not perfectly in order of time. A binary search finds the place inside the hourly file.
- A damaged snapshot falls back to the previous one, then to a full replay. A snapshot can make recovery faster, never wrong.
- **A snapshot may not know more than the journal.** A crash can lose the last few milliseconds of the journal (NFR-5), but a snapshot may already have counted those decisions. Used like that, live counters would hold events that no later replay could ever find, and "replay gives the same answer" would be broken for a day. So recovery looks for the event `S` in the journal. If it is missing, or if events before it are, that snapshot is left out and the older one is used.
- If the shard count changed, snapshots are ignored and recovery does a full replay. That is simpler than splitting them, and it happens rarely.
- **The place in the outcome feed** is the highest one that any snapshot or any journal record after it knows, per partition. Every outcome goes to the shard of its payer at least, so no place gets lost.
- **The journal has no record about snapshots.** The first plan had a `SNAPSHOT_MARKER`. The header says everything recovery needs, so the marker was left out.

---

## 7. Simulator label files (FR-49)

The simulator knows the truth about every request it sends: honest or fraud, and which scenario. That truth goes to a **separate file** and is never sent to Prahari ([10 Simulator spec](10-simulator-spec.md)).

**Format: CSV**, one file per simulator run, plus a small JSON file describing the run.

```
data/sim/
├── run-2026-12-24T10-00-00Z-s42.json
└── labels-2026-12-24T10-00-00Z-s42.csv
```

```csv
request_id,label,scenario,actor_id,step
7f3a9c0e5b2d4e18a6c1f09b3d7e2a45,HONEST,HONEST,,
c41e08d29a7b4f63b5e2d1a08c9f6e37,FRAUD,ACCOUNT_TAKEOVER,ato-0017,1
05d2b7e19c3f4a6688e0c7a1f4b92d3e,FRAUD,ACCOUNT_TAKEOVER,ato-0017,2
1b9d5f7a3c0e4d82a1f6e9c4b7d2a038,FRAUD,MONEY_MULE,mule-0003,1
```

| Column | Meaning |
|---|---|
| `request_id` | Joins to the journal's `requestId`. |
| `label` | `FRAUD` or `HONEST`. |
| `scenario` | Fraud: `ACCOUNT_TAKEOVER`, `MONEY_MULE`, `CARD_TESTING` or `PAYEE_ADD_SPREE` ([01 PRD](01-product-requirements.md) §8). Honest: `HONEST` for ordinary traffic, or one of the simulator's tricky honest behaviours `SALARY_DAY`, `FESTIVAL`, `NEW_PHONE`, `SMALL_SHOP` ([10 Simulator spec](10-simulator-spec.md) §7), so reports can show which honest behaviour a rule wrongly flags. |
| `actor_id` | Which simulated fraud incident (fraudster or campaign). Empty for honest traffic. |
| `step` | Which step of the attack this request was (1 = first). Empty for honest traffic. Lets reports ask "how early did we catch it?" |

The run file holds the seed (FR-51), rate, scenario mix, start time, simulator version and the profile version the simulator wrote (FR-50).

**Why CSV and not JSON lines:** every row has the same five columns, CSV is about half the size, and it opens directly in a spreadsheet or pandas. Anything with a varying shape goes in the run's JSON file.

**Where the files live:** in the configured labels folder (`data/sim/` by default). Each file name is unique per run (start time + seed), so a back-test request can name one by its plain file name ([05 API spec](05-api-spec.md) B1). Names with `/`, `\` or `..` are refused, so the API can't read other files.

**How back-testing uses it:** the job reads the file into a map from `requestId` hash to scenario and incident. Requests with no label are counted as "unlabelled" and left out of fraud and honest totals. Labels are used only for the report: they never enter the engine, rule evaluation or the journal (FR-49).

---

## 8. Data lifecycle

| Data | Stored where | Kept for | How it is deleted |
|---|---|---|---|
| Counters | Memory, inside shards | While the key is active, plus 26 h | Eviction sweep (§4.6). All lost on crash, rebuilt from the journal. |
| Idempotency entries | Memory | 10 minutes | Cache expiry (§5). Rebuilt from the journal on restart. |
| Current rule set | Memory | Until the next publish | Replaced by swap; the old one is garbage-collected when its last request finishes. |
| Current profiles | Memory | Until the next reload | Replaced by swap. |
| Journal segments | `data/journal/` | 7 days (configurable) | Hourly retention sweeper; earlier in low-disk emergency mode, but never the last 48 h (§3.8). |
| Rules, rule versions and mode changes | Postgres | Forever | Never deleted. History is the point (FR-32). |
| Rule sets | Postgres | Forever | Never deleted. Needed to decode old journal records and to roll back (FR-35). |
| Profiles | Postgres | Newest 7 versions | Clean-up after each activation, with cascade delete (§2.3). |
| Back-test jobs and results | Postgres | 90 days | A daily clean-up deletes finished jobs older than 90 days; results go with them by cascade. |
| Blocklist entries | Postgres | Forever | Removal sets `removed_at`; the row stays for history. |
| Snapshots | `data/snapshots/` | Newest 2 per shard | The snapshot writer deletes older ones after a new one is safely renamed. |
| Warm-up journal | `data/warm-up/` | Only during the start | The start deletes it before the decision port opens, or the next start if this one was killed. Its requests are made up. |
| V2 assistant log | Postgres | 90 days | Daily clean-up. |
| Simulator label and run files | `data/sim/` | Until you delete them | Manual. They are small, and back-tests need them. |
| Torn tails of crashed segments | Inside the old segment | Until the segment's retention ends | Never rewritten. The reader just stops there. |

All data is simulated, so there are no personal-data deletion rules to follow. [12 Security and privacy](12-security-and-privacy.md) explains what would change with real users.

---

## Decisions made in this document

These fill gaps the design doc left open. Each is the smallest sensible choice. If any becomes important, it should get its own ADR.

1. **Journal encoding is a hand-written little-endian binary layout**, not Protocol Buffers. Each payload starts with a version byte; new fields are only added at the end (§3.2).
2. **Record frame is `length u32 | type u8 | payload | crc u32`**, CRC32C covering length, type and payload. Max record size 64 KiB. Type `0` is never valid (§3.4).
3. **Times are epoch microseconds UTC (`i64`)** everywhere in files.
4. **Every boot writes a new segment file** (`.r1`, `.r2` suffix within the same hour) and stamps a `bootId` and `shardCount` in the header. This makes torn-tail detection exact: only the last segment of a boot may have one (§3.1, §3.9).
5. **Mid-file corruption is skipped, not fatal**: the reader resyncs to the next valid record, logs an ERROR and counts it. Affected recompute results are reported as "after a journal gap" (§3.9).
6. **Recompute uses a per-shard reorder buffer** (up to 131,072 events, 15-second reorder horizon, longer than the 10 s shard-hang limit) rather than a full sort. Missing sequence numbers are declared lost and counted (§3.10).
7. **Decision ID = the global sequence number.** The sequencer starts each boot at the larger of (last journal sequence + 1) and (current time in microseconds), so IDs stay unique across restarts without extra storage.
8. **Shard touches store the exact key hashes updated.** A record is written only after every accepted shard message has replied; `shardSeq = -1` is used only when a shard thread died (§3.5).
9. **Key hash function is 64-bit XXH3, seed 0**, frozen as part of the file format. Shard = `Long.remainderUnsigned(hash, N)` (§3.5).
10. **Every content edit creates a new rule version; a mode change does not.** Mode changes go in `rule_mode_changes`, matching the API (05 R4, R5). A rule's current content is its newest version and its current mode is its newest mode change, so there is no "current" pointer column (§2.3).
11. **Rule set members are a join table** (`rule_set_rules`, with the mode at publish) instead of an array, for foreign-key safety. Back-test candidates use a plain array plus inline rules as JSON, because jobs are disposable (§2.3).
12. **Rollback inserts a new rule-set version** with `rollback_of` set. Versions only go up (§2.3).
13. **`rule_sets.feature_table`** stores feature names in index order, so journal facts are stored as small numbers yet stay decodable forever (§2.3).
14. **Saving a rule version requires it to compile** (§2.3).
15. **Profile batches use a `WRITING → READY → ACTIVE → RETIRED` status**, with a partial unique index allowing only one `ACTIVE`. Cleanup keeps the 7 newest versions by cascade delete. Table partitioning was not needed at this size (§2.3).
16. **Profile columns match the rule language spec's profile fields exactly** (04 §7.2); that spec is authoritative (§2.3).
17. **There is no API key table.** Keys come from configuration ([12 Security and privacy](12-security-and-privacy.md) §6); Postgres stores only key names in its "who did it" columns (§2.2).
18. **Counters use a column layout**: one `long[]` per counter spec (entity, kind, window and checkpoint) per entity table, a shared bucket head per window size per key (§4.1).
19. **Layout changes after a publish happen lazily and deterministically**: a shard switches layout on the first message carrying a higher rule-set version. New columns are pre-allocated by the publisher, so the shard never pauses or allocates for a publish (§4.4).
20. **One payer set per key, in pooled power-of-two `long[]` arrays, with the newest bucket of each payer** (since M12; before, one set per bucket). Saturation is sticky until the saturated buckets leave the window (`saturatedUntil`) (§4.3).
21. **Eviction threshold is 26 hours of inactivity** by shard event time (24 h + one 2 h bucket) (§4.6).
22. **Idempotency cache has a 5-million-entry safety cap** and caches fallback decisions too (§5).
23. **Snapshots show one exact moment without stopping the shard.** The shard copies a page of 256 keys before it changes it; a separate thread writes. A snapshot that holds events the journal lost is not used (§6).
24. **The blocklist lives in Postgres and in a map**, not in the shards and not in the journal. A decision records what it read there (§2.6, §3.7).
25. **The place in the outcome feed comes from the journal's `OUTCOME` records and the snapshots on restart**, not from Kafka's committed offsets (§3.7).
26. **Simulator labels are CSV** with a JSON run-description file, both in the configured labels folder with per-run unique names (§7).27. **Journal emergency mode**: on low disk, delete old segments early but never the last 48 hours (§3.8).
28. **Back-test jobs and V2 assistant logs are kept 90 days** (§8).
29. **The journal `DECISION` record also stores the caller's `is_new` flags (flag bits), `client_time` and `metadata`**, so facts replay sees the request fields rules use and the API spec's "metadata is journaled" holds (§3.5).
30. **A full or slow journal disk never blocks decisions and never silently drops records**: the writer retries, its queue fills, and new requests get `FALLBACK_OVERLOAD` (§3.8).
31. **Rule-set versions are numbered by the server** (highest + 1, under the publish lock), not by an identity column. A refused publish leaves no gap, and the primary key still stops a second process from using the same number (§2.2, §2.5).
32. **The first start publishes an empty rule set** as version 1, by `prahari`. If there is a journal but no rule set, Prahari refuses to start: the database and the data directory don't belong together (§2.5).
