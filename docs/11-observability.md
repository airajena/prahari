# 11 · Observability and runbook

> **What is this document?**
> How we watch Prahari while it runs, and what to do when something goes wrong. It lists every metric, what we log (and what we never log), the Grafana dashboards, the alerts, and a step-by-step guide for fixing common problems.
> Teams usually split this into an **observability doc** (or "monitoring plan") and a **runbook** (also called a "playbook" or "on-call guide"). SRE (Site Reliability Engineering) teams write runbooks so that whoever is on call at 3 a.m. can fix a problem without having designed the system. We keep both in one file because the project is small.

| | |
|---|---|
| **Status** | Draft v1 |
| **Owner** | Aira Jena |
| **Last updated** | 2026-12-24 |
| **Related** | [02 Requirements spec](02-requirements-spec.md) (NFR-10), [03 Design doc](03-design-doc.md), [07 Failure modes](07-failure-modes.md), [09 Benchmark plan](09-benchmark-plan.md) |

---

## 1. What "observability" means

**Observability** means being able to answer "what is the system doing right now, and why?" from the outside, without attaching a debugger or adding new code.

There are three classic tools for this. People call them the **three pillars**.

| Pillar | What it is | Everyday comparison | Example in Prahari |
|---|---|---|---|
| **Metrics** | Numbers measured over time: counts, rates, durations. Cheap to collect, easy to graph and alert on. | A car's dashboard: speed, fuel, temperature. | "p99 decision latency is 3.1 ms." "12 fallbacks in the last minute." |
| **Logs** | Text records of individual events, with details. | The car's service history. | "Rule set v42 published by `analyst-aira`, 17 rules, 1 new counter." |
| **Traces** | The path of one request through many services, with the time spent in each. | A parcel's tracking history across depots. | (not used, see below) |

### Why we skip traces

Traces earn their keep when one user request hops across many services: an API gateway, then service A, then service B, then a database. Without a trace you can't tell which hop was slow.

Prahari is **one Java process**. A decision never leaves the process (apart from the gRPC call coming in). The parts of a decision we care about (waiting for shards, evaluating rules) are already measured by metrics such as engine latency and per-shard service time. And the **journal** already records every decision in full, including its timing (FR-38). So traces would add a library and a tracing backend for very little new information.

**Decision: Prahari uses metrics + structured logs. No distributed tracing.** If Prahari ever runs on many machines (see [14 Multi-node design](14-multi-node-design.md)), traces become worth adding.

### The tools

```mermaid
flowchart LR
    P[Prahari process<br/>Micrometer meters] -- "/actuator/prometheus<br/>(scraped every 5 s)" --> PROM[(Prometheus<br/>stores time series)]
    PROM --> GRAF[Grafana<br/>dashboards]
    PROM --> ALERT[Alert rules<br/>alerts.yml]
    P -- JSON log lines --> LOGS[(stdout + logs/ folder)]
    P -- every decision --> J[(Journal<br/>the per-decision record)]
```

- **Micrometer** is a Java library for recording metrics. It's to metrics what SLF4J is to logging: one API, many backends.
- **Prometheus** is a database for metrics. Every few seconds it calls Prahari's `/actuator/prometheus` endpoint (this is called **scraping**) and stores the numbers.
- **Grafana** draws graphs from Prometheus data.
- All three run locally with Docker Compose (see [03 Design doc §15](03-design-doc.md#15-tech-stack-and-repository-layout)).

---

## 2. Metric basics (read this before the catalog)

### 2.1 The three metric types we use

| Type | What it is | Example | How you usually graph it |
|---|---|---|---|
| **Counter** | A number that only goes up (resets to 0 on restart). | Total decisions made. | As a **rate**: `rate(x[1m])` = "per second, averaged over the last minute". The raw total is rarely useful. |
| **Gauge** | A number that goes up and down. A reading at one moment. | Current queue depth. Current rule-set version. | Directly. |
| **Histogram** | Counts how many measurements fell into each bucket ("under 1 ms", "under 2 ms", ...). Lets you compute percentiles. | Decision latency. | As percentiles: `histogram_quantile(0.99, ...)` gives an estimated p99. |

**Why histograms and not averages?** An average hides the slow requests. If 99 requests take 1 ms and one takes 500 ms, the average is about 6 ms, which describes nobody. p99 and p99.9 show the slow tail that users actually feel (see [glossary](glossary.md): *tail latency*).

**Histogram precision:** Prometheus percentiles are *estimates* based on bucket edges. They're good for dashboards and alerts. The exact, published latency numbers come from **HdrHistogram** in the load harness, measured from the client side (see [09 Benchmark plan](09-benchmark-plan.md)). The server can't see time a request spent in the network or in a queue before the server code ran, so client-side measurement is the honest source for NFR-1.

### 2.2 Labels

A **label** is a tag on a metric that splits it into groups. For example `prahari_decisions_total{action="BLOCK", checkpoint="PAYMENT"}`.

Every unique combination of label values becomes a **separate time series** that Prometheus stores and keeps in memory. That leads to the most important rule in this document.

### 2.3 Warning: never use high-cardinality labels

**Cardinality** means "how many different values a label can have".

- `action` has 4 values. That's **low cardinality**: fine.
- `shard` has N values (a handful). Fine.
- `rule_id` has as many values as there are rules (tens, maybe a few hundred). Acceptable, because we control it.
- `userId` has 200,000+ values and grows forever. That's **high cardinality**: **never do this.**

**Why it's so bad:** say we labelled the latency histogram by `userId`. A histogram has about 12 series per label combination (one per bucket, plus a count and a sum). 200,000 users × 12 = **2.4 million time series** from one metric. Prometheus would use gigabytes of memory and slow to a crawl. Inside Prahari, Micrometer would create a meter object for every user, which is a slow memory leak that breaks NFR-6 (heap under 2 GB) and creates objects on the hot path, which breaks NFR-7.

**Never use these as labels:**

| Never a label | Why | Where this information lives instead |
|---|---|---|
| `userId`, `payeeId`, `deviceId` | Unbounded; also personal data (see [12 Security](12-security-and-privacy.md)) | The journal |
| `requestId`, `decisionId` | Unique per request: one series per request | The journal |
| `amount` or any raw number | Unbounded | Histograms (as the measured value, not a label) |
| Counter key hashes | Unbounded | The journal; per-shard totals in metrics |
| Rule text or rule version | Text is secret; versions grow on every edit | Postgres |
| Exception messages | Unbounded free text | Logs |

**Rule of thumb:** if you can't list every possible value of a label on one page, it isn't a label. Put it in the journal or a log line.

### 2.4 Naming conventions

- Every Prahari metric starts with `prahari_`.
- Units are always base units: **seconds** (not milliseconds) and **bytes**. The unit is in the name: `_seconds`, `_bytes`.
- Counters end in `_total`.
- In Java code you write a dotted name, for example `Timer.builder("prahari.decision.latency")`. Micrometer's Prometheus registry turns it into `prahari_decision_latency_seconds` automatically.
- For a histogram made with Micrometer there is also a gauge with the suffix `_max`: the largest value of the last few minutes. The histograms of the engine and the shards don't have one.

### 2.5 Recording metrics without slowing the hot path

Shard owner threads must never block, log or allocate (see [03 Design doc §5](03-design-doc.md#5-threading-model), NFR-7). So:

- `prahari-core` doesn't depend on Micrometer. It counts for itself, in plain numbers and in small histograms of its own (`DecisionStats`, `ShardStats`). This keeps the core free of framework code (NFR-13).
- A shard's counters belong to its owner thread, and no other thread may look at them. So the owner **copies** a few totals to where others can read them: whenever it has nothing to do, and every 16 messages when it is busy.
- `EngineMetrics` in `prahari-server` reads all of this **when Prometheus asks**, and not before. A decision does no work for Prometheus.
- What happens outside the hot path (publishes, reloads, back-tests, journal syncs) uses ordinary Micrometer meters. They are created once at startup, never per request.
- Every label value that is known in advance is there from the start with the value 0. Otherwise the first fallback would create a new series that starts at 1, and `rate()` would not see any increase.
- The allocation tests (NFR-7) run with all of this turned on, so if counting allocated anything on a shard thread, they would fail.

### 2.6 Histogram buckets

Micrometer can generate a large default set of buckets. We set them explicitly instead, so each histogram stays small and the bucket edges line up with our targets:

| Histogram family | Bucket edges |
|---|---|
| Decision and engine latency | 50 µs, 100 µs, 250 µs, 500 µs, 1 ms, 2 ms, 5 ms, 10 ms, 20 ms, 50 ms |
| Shard service time | 1 µs, 5 µs, 10 µs, 50 µs, 100 µs, 500 µs, 1 ms, 5 ms |
| Journal fsync | 100 µs, 500 µs, 1 ms, 2 ms, 5 ms, 10 ms, 20 ms, 50 ms, 100 ms |
| Journal commit delay | 1 ms, 2 ms, 5 ms, 6 ms, 7 ms, 8 ms, 10 ms, 15 ms, 20 ms, 50 ms, 100 ms |
| Journal batch size | 1, 2, 4, 8, 16, 32, 64, 128, 256 records |
| Back-test job duration | 1 s, 5 s, 15 s, 30 s, 1 min, 5 min, 15 min, 1 h |
| Admin API requests | 5 ms, 20 ms, 100 ms, 500 ms, 2 s, 10 s |
| GC pauses | 1 ms, 5 ms, 20 ms, 100 ms, 500 ms |

500 µs, 5 ms and 20 ms are on purpose: they are the NFR-2 target, the NFR-1 target and the default time limit (FR-7). An alert at "p99 > 5 ms" is then exact, not interpolated.

---

## 3. Metric catalog

Columns: **type** (counter / gauge / histogram), **labels**, and **why it matters**. A test compares sections 3.1 to 3.5 with what a running server really has.

`MetricsTest` reads the tables of §3.1 to §3.5 and compares them with a running server. If a metric, its type, a label or a listed label value differs, or if the server has a `prahari_` metric that is not listed here, the build fails.

### 3.1 Decisions

| Metric (Prometheus name) | Type | Labels | Why it matters |
|---|---|---|---|
| `prahari_decision_latency_seconds` | Histogram | `checkpoint` | **End-to-end server latency**: from the gRPC handler receiving the request to the response being handed back to gRPC. Repeated requests are included, refused ones are not. The headline health number. Compare its p99 with NFR-1 (5 ms) and the time limit (20 ms). |
| `prahari_engine_latency_seconds` | Histogram | `checkpoint` | **Engine-only latency**: from sequence stamp (step 3 of [design §3](03-design-doc.md#3-one-decision-step-by-step)) to decision made. Excludes gRPC, serialization and repeated requests. Compare with NFR-2 (500 µs). If end-to-end is slow but engine is fast, the problem is in the network layer, not the engine. |
| `prahari_decisions_total` | Counter | `checkpoint`, `action` | How many `ALLOW` / `CHALLENGE` / `REVIEW` / `BLOCK` decisions per second. Fallbacks are included, and a repeated request counts once. A sudden jump in `BLOCK` or `REVIEW` usually means a bad rule (runbook §8.4). |
| `prahari_rule_matches_total` | Counter | `rule_id`, `mode` (`live` / `shadow`) | How often each rule matches. For shadow rules this is the whole point of shadow mode: "what would this rule have done?" (FR-6). |
| `prahari_rule_errors_total` | Counter | `rule_id` | Times a rule could not be evaluated ([07](07-failure-modes.md) FM-RUL-5). The language makes this impossible, so anything above zero is a bug in Prahari. |
| `prahari_fallbacks_total` | Counter | `checkpoint`, `reason` (`timeout` / `overload`) | Every fallback decision (FR-7, FR-8, FR-9). `timeout` means shards were too slow; `overload` means a queue was full. A healthy system has almost none. |
| `prahari_late_shard_replies_total` | Counter | `shard` | Shard replies that were not there at the deadline ([design §11](03-design-doc.md#11-time-limit-fallback-and-load-shedding)). Rising together with timeouts points to a slow shard. |
| `prahari_idempotency_hits_total` | Counter | `kind` (`completed` / `in_flight`) | Retries answered from the cache. `completed` = the first request had already finished; `in_flight` = a repeat that came while the first was still being decided, and waited for it (FR-11, FR-12). A spike means callers are retrying a lot, which often means they're seeing timeouts. |
| `prahari_idempotency_conflicts_total` | Counter | none | Same `requestId` with a different payload ([design §12](03-design-doc.md#12-idempotency)). Should be zero. Non-zero means a buggy caller. |
| `prahari_idempotency_cache_entries` | Gauge | none | Size of the idempotency cache. It should level off at roughly request rate × 10 minutes. Steady growth means entries aren't expiring. |
| `prahari_idempotency_size_evictions_total` | Counter | none | Answers forgotten before their 10 minutes were over, because the cache was full (5 million entries, [06 §5](06-data-and-storage.md)). Above zero means a retry could be counted twice. |
| `prahari_decision_errors_total` | Counter | `code` (`INVALID_ARGUMENT` / `ALREADY_EXISTS` / `INTERNAL`) | Requests that got an error instead of a decision, by gRPC status. `ALREADY_EXISTS` is an idempotency conflict, `INTERNAL` a bug. |
| `prahari_profile_misses_total` | Counter | `entity` (`user` / `payee`) | Decisions for a payer or a payee without a profile, who got the defaults (FR-25). Some are normal: new people. Nearly all of them means that the profiles are missing. |
| `prahari_clock_skew_seconds` | Gauge | none | How far Prahari's receive clock is ahead of the computer's clock (negative: behind). Prahari's clock never goes backwards ([07 §12](07-failure-modes.md)), so after someone sets the computer's clock back, this shows by how much. |

### 3.2 Shards and counters

`shard` is a number from 0 to N−1, so it's low-cardinality.

| Metric | Type | Labels | Why it matters |
|---|---|---|---|
| `prahari_shard_queue_depth` | Gauge | `shard` | Messages waiting in each shard's queue. Near capacity means load shedding is about to start (FR-9). |
| `prahari_shard_queue_capacity` | Gauge | `shard` | The queue's fixed size. Exists so dashboards and alerts can show depth as a percentage. |
| `prahari_shard_service_seconds` | Histogram | `shard` | Time a shard takes to handle one "read then add" message, without the wait in its queue. If one shard is much slower than the others, look for a hot key (or a GC pause hitting that thread). |
| `prahari_hot_key_share` | Gauge | `shard`, `rank` (`1` / `2` / `3`) | Part of the shard's messages taken by each of its three hottest keys in the last 10 seconds, 0 if there is none (FR-56). Labelled by **rank, not key**, to avoid high cardinality. The admin API names the keys (`GET /api/v1/hot-keys`, [05](05-api-spec.md) K1). |
| `prahari_shard_messages_total` | Counter | `shard` | Messages handled. `rate()` of this gives **messages per second per shard**. Shards should be roughly equal; one shard far above the rest is the signature of a hot key. |
| `prahari_shard_errors_total` | Counter | `shard` | Messages that failed because of a bug ([07](07-failure-modes.md) FM-SHD-5). The request got an overload fallback, and the shard counted nothing. Should be zero. |
| `prahari_shard_alive` | Gauge | `shard` | 1, or 0 after the shard died of a bug ([07](07-failure-modes.md) FM-SHD-1). Prahari then ends by itself, so a 0 is rarely seen. |
| `prahari_shard_heartbeat_age_seconds` | Gauge | `shard` | How long ago the thread of the shard last gave a sign of life. It gives one with every message, and every 10 ms if there is none, so some milliseconds are normal. If it keeps growing, the thread hangs (FM-SHD-2). |
| `prahari_shard_keys` | Gauge | `shard` | Number of counter keys held. Tracks memory use (NFR-6). It should rise and then level off as eviction catches up. |
| `prahari_shard_evictions_total` | Counter | `shard` | Keys removed after 26 hours with no events, measured in event time (FR-20). If this stays at zero for more than a day while keys grow, the eviction sweep is broken (runbook §8.6). |
| `prahari_distinct_saturations_total` | Counter | `shard` | Values that a distinct counter did not count because it already had 10,000 (FR-21). Expected for giant payees. A sudden rise can mean a rule is tracking the wrong thing. |
| `prahari_distinct_pool_misses_total` | Counter | `shard` | Payer sets that had to be created because no set of that size was free ([06 §4](06-data-and-storage.md)). Rises at the start and with new payees, then stays flat. |
| `prahari_counter_out_of_window_drops_total` | Counter | `shard` | Times a counter ignored an event because it was older than the counter's whole window ([design §7](03-design-doc.md#7-counters-in-detail), FR-55). Almost always a late outcome: a chargeback of two hours ago is counted for 24 hours, but not for 1 minute and 1 hour. Without an outcome feed it should be almost zero. |
| `prahari_shard_sequence` | Gauge | `shard` | The shard's last `shardSeq`. Useful for checking recovery replayed the expected number of events. |

### 3.3 Journal

| Metric | Type | Labels | Why it matters |
|---|---|---|---|
| `prahari_journal_queue_depth` | Gauge | none | Records waiting for the journal writer thread. If it keeps growing, the disk can't keep up. |
| `prahari_journal_queue_capacity` | Gauge | none | The queue's fixed size. Each request reserves a slot before contacting shards; when none is free it gets `FALLBACK_OVERLOAD` ([design §11](03-design-doc.md#11-time-limit-fallback-and-load-shedding), [07 Failure modes](07-failure-modes.md) FM-JRN-3). |
| `prahari_journal_batch_records` | Histogram | none | Records written per group commit. Shows group commit working: under load, batches grow toward 256. |
| `prahari_journal_fsync_seconds` | Histogram | none | Time for each fsync. Slow fsync makes the crash-loss window bigger than NFR-5's 5 ms. |
| `prahari_journal_commit_delay_seconds` | Histogram | none | Time from a record being handed to the writer until its fsync finished, for the oldest record of each group commit. This is the real-world measure of NFR-5 ("at most ~5 ms of decisions lost in a crash"). |
| `prahari_journal_bytes_written_total` | Counter | none | Bytes written. `rate()` gives MB/s, which tells you how fast the disk will fill (runbook §8.3). |
| `prahari_journal_records_written_total` | Counter | none | Records written. Mostly decisions; the others are the messages between the parts of a split payee ([03](03-design-doc.md) §14.2). |
| `prahari_journal_unrecorded_total` | Counter | none | Overload fallbacks that have no journal record, because the journal itself had no room ([07](07-failure-modes.md) FM-JRN-3). |
| `prahari_journal_disk_used_bytes` | Gauge | none | Total size of all journal segments. |
| `prahari_journal_disk_free_bytes` | Gauge | none | Free space on the disk holding the journal. |
| `prahari_journal_segments` | Gauge | none | Number of segment files. With hourly segments and 7-day retention, it should hover around 168. |
| `prahari_journal_write_errors_total` | Counter | none | Failed writes or fsyncs (for example, disk full). Any value above zero is serious. |
| `prahari_journal_corrupt_records_total` | Counter | `kind` (`torn_tail` / `mid_file`) | Damaged places found while reading the journal at startup (FR-39). `torn_tail` after a crash is normal. `mid_file` is real corruption (runbook §8.7). |
| `prahari_journal_skipped_bytes_total` | Counter | none | Bytes in those damaged places. |

### 3.4 Recovery, rules, profiles and back-tests

| Metric | Type | Labels | Why it matters |
|---|---|---|---|
| `prahari_recovery_duration_seconds` | Gauge | `phase` (`rules` / `profiles` / `replay` / `idempotency` / `warm_up` / `total`) | How long the last startup recovery took, split by phase. `total` ends when the decision port opens. Compare it with NFR-8 (under 60 s). Set once at startup. |
| `prahari_recovery_records_replayed` | Gauge | none | How many journal records the last recovery replayed. Divide by `replay` time for records per second. |
| `prahari_recovery_snapshots` | Gauge | none | How many shards the last recovery continued from a snapshot: all of them, or 0 if it replayed the whole day (FR-45). |
| `prahari_snapshots_total` | Counter | `result` (`written` / `failed`) | Snapshots since the start. A failed one costs nothing now, but if they keep failing, the next restart is slow. |
| `prahari_snapshot_age_seconds` | Gauge | `shard` | Time since the shard's last snapshot, or since the start. Normally at most a little over 5 minutes. Keeps growing for a shard without events, which needs no new one. |
| `prahari_snapshot_pause_seconds` | Histogram | `shard` | The longest that copying a snapshot held up a single message, once per snapshot ([06](06-data-and-storage.md) §6.1). This is the part that callers can feel. Writing the file happens on another thread. |
| `prahari_snapshot_bytes` | Gauge | `shard` | Size of the shard's last snapshot. |
| `prahari_snapshot_load_failures_total` | Counter | none | Snapshots that the last recovery could not use, because they were damaged or knew events that the journal had lost ([07](07-failure-modes.md) FM-REC-5). |
| `prahari_recovery_in_progress` | Gauge | none | 1 until the decision port opens, then 0. |
| `prahari_recompute_shard_gaps_total` | Counter | none | Places where events of a shard are missing in the journal ([06 §3.10](06-data-and-storage.md)). One per shard is normal after a crash. More means a damaged or missing file. |
| `prahari_recompute_unknown_seq_total` | Counter | none | Shard messages whose number is unknown, because the shard died before it answered. |
| `prahari_recompute_unknown_rule_set_total` | Counter | none | Decisions made with a rule set that Postgres does not have ([07](07-failure-modes.md) FM-REC-4). Should be zero. Otherwise the database is probably an old copy. |
| `prahari_ruleset_version` | Gauge | none | The live rule-set version. When it changes, Grafana draws a line on every graph (an "annotation") so you can see "things changed right after publish". |
| `prahari_ruleset_publishes_total` | Counter | `result` (`success` / `compile_error` / `invalid_config` / `failed`) | Publish attempts, without rollbacks. `failed` is everything else, such as a version conflict or a missing database. Failed publishes are safe (FR-33) but worth seeing. |
| `prahari_ruleset_rollbacks_total` | Counter | none | Successful rollbacks (FR-35). Each one usually deserves a short write-up of why. |
| `prahari_ruleset_rules` | Gauge | `mode` (`live` / `shadow`) | How many rules are running in each mode. |
| `prahari_rule_rollout_percent` | Gauge | `rule_id` | For how many percent of the payers each live rule is live (FR-36). Outside of them a match counts as `mode="shadow"` in `prahari_rule_matches_total`, so the two series of one rule show it inside and outside its rollout. |
| `prahari_ruleset_cold_counters` | Gauge | none | Counters that started empty at the last publish ([design §10](03-design-doc.md#10-rules-lifecycle-and-hot-swap)). Rules using them under-count for up to 24 hours. |
| `prahari_profile_version` | Gauge | none | The loaded profile version (FR-24). |
| `prahari_profile_reloads_total` | Counter | `result` (`success` / `failed`) | Profile reloads (FR-22). A failed reload keeps the old profiles, so it's safe, but someone should know. |
| `prahari_profiles_loaded` | Gauge | `entity` (`user` / `payee`) | Profiles in memory. A sudden drop after reload means a bad nightly load. |
| `prahari_backtest_duration_seconds` | Histogram | `result` (`success` / `failed` / `cancelled`) | How long back-test jobs take (FR-42). |
| `prahari_backtest_jobs` | Gauge | `state` (`queued` / `running`) | Back-test jobs waiting or running. |
| `prahari_backtest_records_replayed_total` | Counter | none | Back-test replay speed. Compare with live latency to check FR-43 (back-tests don't slow live traffic). |
| `prahari_backtest_throttled_seconds_total` | Counter | none | Time that back-tests rested to leave the computer to live decisions. About three quarters of their duration is normal. |
| `prahari_backfill_duration_seconds` | Histogram | `result` (`success` / `failed`) | How long backfill jobs take (FR-37). At least 15 seconds if the publish was just before. |
| `prahari_postgres_up` | Gauge | none | 1 if Postgres answered at the last check, every 2 seconds. With 0, decisions go on, but admin actions fail ([07](07-failure-modes.md) FM-PG-2). |

### 3.5 Admin API, outcome feed and blocklist

| Metric | Type | Labels | Why it matters |
|---|---|---|---|
| `http_server_requests_seconds` | Histogram | `method`, `uri`, `status`, `outcome`, `exception`, `error` | Admin API speed and errors. These are the labels Spring adds by itself. It uses the URI **template** (for example `/api/v1/rules/{id}`), not the real URI, so cardinality stays low. Never change that. |
| `prahari_admin_auth_failures_total` | Counter | none | Admin requests with a missing or wrong API key (FR-47). A burst could be someone guessing keys (see [12 Security](12-security-and-privacy.md)). |
| `prahari_outcome_events_total` | Counter | `type` (`SUCCESS` / `FAILED` / `CHARGEBACK` / `FRAUD_CONFIRMED`) | Outcomes taken from the feed (FR-52, [05](05-api-spec.md) §4). If this stops while payments go on, the feed is broken, and rules on outcomes become blind without any other sign. |
| `prahari_outcomes_too_old_total` | Counter | none | Outcomes that no counter could use, because the event was more than 24 hours ago (FR-55). They are in the journal all the same. Many chargebacks are that late, so this is normal. |
| `prahari_outcomes_dlq_total` | Counter | none | Messages that could not be used and were put aside in `payment-outcomes.dlq` ([07](07-failure-modes.md) FM-KFK-2). Should be zero. Otherwise the log says what is wrong with them. |
| `prahari_outcome_event_age_seconds` | Histogram | none | How long ago the event was when Prahari heard of it (FR-55). |
| `prahari_outcome_consumer_lag_records` | Gauge | none | Messages that wait in Kafka. Keeps its last value while Kafka is away. |
| `prahari_blocklist_entries` | Gauge | `kind` (`device` / `payee`) | Devices and payees on the blocklist (FR-54). |

### 3.6 JVM and process (provided by Micrometer and Spring Boot)

| Metric | Type | Why it matters |
|---|---|---|
| `jvm_memory_used_bytes{area, id}` | Gauge | Heap and non-heap use. Check against NFR-6 (heap under 2 GB at 200,000 users). |
| `jvm_gc_pause_seconds` | Histogram-like timer | GC pauses. A GC pause stops threads, so it shows up directly as tail latency. |
| `jvm_gc_memory_allocated_bytes_total` | Counter | Allocation rate. If the hot path is allocation-free (NFR-7), this stays low even under heavy load. |
| `jvm_threads_live_threads` | Gauge | Platform thread count. Virtual threads aren't included, so this should stay flat. |
| `process_cpu_usage`, `system_cpu_usage` | Gauge | CPU. On a laptop, the load generator competes with Prahari for CPU ([design §17](03-design-doc.md#17-risks-and-open-questions)). |
| `process_uptime_seconds` | Gauge | Used by the "recovery too slow" alert to fire only soon after a start. |

### 3.7 Metrics of features that are not built

Names that are reserved for them, so that the documents agree.

| Metric | Type | Labels | Why it matters |
|---|---|---|---|
| `prahari_assist_requests_total` | Counter | `result` (`compiled` / `compile_failed` / `provider_error`) | LLM rule assistant outcomes (FR-58, FR-59). |
| `prahari_assist_latency_seconds` | Histogram | none | Time the LLM call takes. |

---

## 4. Logging

### 4.1 Structured JSON logs

Every log line is one JSON object, not free text. For example:

```json
{"ts":"2026-12-24T10:15:02.114Z","level":"INFO","logger":"io.github.airajena.prahari.server.rules.Publisher",
 "thread":"tomcat-handler-17","event":"ruleset_published",
 "msg":"rule set 42 replaces 41, 12 live and 5 shadow rules, by analyst-aira","traceId":"5f0c61d29a7be344",
 "ruleSetVersion":42,"previousVersion":41,"liveRules":12,"shadowRules":5,"actor":"analyst-aira"}
```

**Why JSON?** A human can still read it, and tools can filter it ("show every `ruleset_published` event by `analyst-aira`") without fragile text parsing.

- `JsonLogFormat` writes the lines, through Spring Boot's structured logging. In the code a message starts with its event name (`"ruleset_published: rule set {} ..."`), and the class turns this into the two fields `event` and `msg`.
- Lines go to stdout and to `logs/prahari.log` (`PRAHARI_LOG_DIR` changes the folder). The file starts anew every day and at 50 MB. Files older than 14 days are deleted, and so are the oldest ones beyond 1 GB in total.
- With the `dev` profile the console shows plain text, which is easier to read. The file is JSON all the same. `./gradlew bootRun` uses this profile unless `SPRING_PROFILES_ACTIVE` says otherwise.
- Every line has `ts`, `level`, `logger`, `thread` and `msg`. Prahari's own lines also have `event` (a short, fixed name for machines) and, where it makes sense, fields such as `ruleSetVersion`, `profileVersion`, `jobId`, `actor` and `requestId`. Lines written during an admin request have its `traceId`, the same one that an error answer shows. Errors have a `stackTrace`.

### 4.2 The golden rule: the journal is the per-decision record

**Prahari never writes a log line per decision.** At 5,000 decisions per second that would be 5,000 log lines per second. Logging is slow (string formatting, allocation, sometimes locks and disk I/O). It would wreck latency, break the allocation-free hot path (NFR-7), and fill the disk.

The **journal** already records every decision with all its facts, rules and timing (FR-38), in a compact binary form, written in batches off the request path. **If you need to know what happened to one request, look it up in the journal**, not the logs. The journal inspect command (built in M5, see [13 Implementation plan](13-implementation-plan.md)) prints a decision by `requestId` or sequence number:

```
./gradlew :prahari-core:journalInspect --args="data/journal request <requestId>"
```

Specific rules:

- **Shard owner threads never log.** Not even at DEBUG. If a shard notices something (a saturation, a dropped event), it increments a counter.
- **Fallbacks are metrics, not logs.** A summary is logged as one WARN line at most every 10 seconds, such as "37 decisions without rules since the last summary (31 timeouts, 6 overloads)", and only when there were any.
- **Request handlers log only idempotency conflicts and unexpected errors**, at most one line per kind of problem every 10 seconds, and include the `requestId` so the decision can be found in the journal.

### 4.3 What to log

| Log | Level | Example `event` |
|---|---|---|
| Startup phases and their durations | INFO | `recovery_phase_done` (phase, seconds), `recovery_done` (what the journal held) |
| Port opened, ready for traffic | INFO | `decision_port_open` |
| Rule set published / rolled back | INFO | `ruleset_published`, `ruleset_rolled_back` |
| Publish failed to compile | INFO | `ruleset_publish_rejected` (rule IDs and the number of problems; the messages are in the answer) |
| Publish created cold-start counters | WARN | `ruleset_cold_counters` |
| Profile reload done / failed | INFO / ERROR | `profiles_reloaded`, `profiles_reload_failed` |
| Back-test job start / end | INFO | `backtest_started`, `backtest_finished` (outcome, seconds, records read, records per second) |
| Back-test stopped by a restart | WARN | `backtest_interrupted` |
| Back-test failed for a reason nobody planned for | ERROR | `backtest_failed` |
| Backfill start / end | INFO | `backfill_started`, `backfill_finished` (result, seconds, records read, keys filled) |
| Backfill stopped by a restart, and begun again | INFO | `backfill_interrupted`, `backfill_repeated` |
| Backfill failed for a reason nobody planned for | ERROR | `backfill_failed` |
| Every admin action (the audit log) | INFO, logger `prahari.audit` | `audit` (see [12 Security §6](12-security-and-privacy.md)) |
| Admin auth failure | WARN, rate-limited | `admin_auth_failed` (source IP, never the key) |
| Torn record skipped at end of journal | WARN | `journal_torn_tail_skipped` |
| Mid-file journal corruption | ERROR | `journal_corruption` (file, offset, bytes) |
| Events missing in the journal | WARN | `counter_gap` |
| Same request ID with different details | WARN, rate-limited | `idempotency_conflict` |
| A decision failed because of a bug | ERROR, rate-limited | `decision_failed` |
| Journal write or fsync failed | ERROR | `journal_write_failed` |
| Fallback summary | WARN, at most every 10 s | `fallback_summary` |
| Old journal segment deleted by retention | INFO | `journal_segment_deleted` |
| Blocklist loaded, or an entry added | INFO | `blocklist_loaded`, `blocklist_added` (entry number and request ID, never the device or payee) |
| Outcome feed starts to read, or Kafka does not answer | INFO / WARN | `outcome_feed`, `outcome_feed_waits` |
| A message of the feed cannot be used | ERROR | `outcome_unusable` (partition, offset, reason, never the message) |
| The feed waits for Postgres or for the topic of unusable messages | WARN | `blocklist_not_saved`, `outcome_not_put_aside` |

### 4.4 What never to log

| Never log | Why |
|---|---|
| One line per decision | See §4.2. The journal is the record. |
| API keys, passwords, database URLs with credentials, LLM API keys | Logs get copied, shared and pasted into tickets. A secret in a log is a leaked secret (NFR-11). |
| Rule condition text (the thresholds) | Rules are the fraud team's secrets. Log the rule ID and version only (see [12 Security](12-security-and-privacy.md), rule leakage). |
| User, payee or device IDs at INFO or above | Personal data in a real deployment. Use the `requestId` to find details in the journal. |
| Full request payloads | Same reason. |
| Stack traces in a tight loop | Rate-limit them. Prahari logs one per error type every 10 seconds. |

### 4.5 Log levels

| Level | Meaning | Default on? |
|---|---|---|
| **ERROR** | A human needs to act. Something is broken or data may be at risk. | Yes |
| **WARN** | Degraded but still working, or something to check later. | Yes |
| **INFO** | Normal lifecycle events: startup, publish, reload, jobs, admin actions. A few lines per minute, not per request. | Yes |
| **DEBUG** | Not used by Prahari itself. Libraries have it, off by default. Never on the hot path, even at DEBUG. | No |
| **TRACE** | Not used. | No |

---

## 5. Dashboards (Grafana)

Two dashboards, both stored as JSON files in the repo under `deploy/grafana/dashboards/` and loaded automatically by Grafana's provisioning when Docker Compose starts.

### 5.1 "Prahari: Overview" dashboard

The first screen on-call looks at. It answers: "Is Prahari healthy, and are decisions sensible?"

| # | Panel | Shows | Built from |
|---|---|---|---|
| 1 | Decisions per second | Total rate, stacked by action | `rate(prahari_decisions_total[...])` |
| 2 | End-to-end latency | p50, p99, p99.9 with a 5 ms target line and a 20 ms time-limit line | `prahari_decision_latency_seconds` |
| 3 | Engine latency | p50, p99 with a 500 µs target line | `prahari_engine_latency_seconds` |
| 4 | Fallback rate | Fallbacks as % of decisions, split by reason, 1% line | `prahari_fallbacks_total` ÷ `prahari_decisions_total` |
| 5 | Action mix | % of decisions per action over time | `prahari_decisions_total` |
| 6 | Top live rules | Top 10 live rules by match rate | `topk(10, rate(prahari_rule_matches_total{mode="live"}[5m]))` |
| 7 | Top shadow rules | Top 10 shadow rules by match rate | same, `mode="shadow"` |
| 8 | Idempotency | Hit rate by kind, conflicts | `prahari_idempotency_*` |
| 9 | Versions | Stat panels: live rule-set version, profile version, live/shadow rule counts | `prahari_ruleset_version`, `prahari_profile_version`, `prahari_ruleset_rules` |
| 10 | Heap; GC pauses (two panels) | Heap used vs 2 GB line; GC pause p99 | JVM metrics |
| 11 | CPU | Process and system CPU | JVM metrics |
| 12 | Last recovery | Stat: total recovery seconds (60 s threshold) | `prahari_recovery_duration_seconds{phase="total"}` |
| 13 | Alerts | What fires, and since when, at the top of the dashboard | `ALERTS{alertstate="firing"}` |
| 14 | Rules in rollout | For how many percent of the payers each partly live rule is live | `prahari_rule_rollout_percent < 100` |
| 15 | Matches inside and outside of the rollout | The same rules: matches that count, and matches that only show what 100% would do | `prahari_rule_matches_total` |
| 16 | Outcomes per second | `SUCCESS`, `FAILED`, `CHARGEBACK`, `FRAUD_CONFIRMED` | `rate(prahari_outcome_events_total[...])` |
| 17 | Outcomes waiting | Messages in Kafka that Prahari has not read | `prahari_outcome_consumer_lag_records` |
| 18 | Blocklist and refused outcomes | Stat: devices, payees, unusable messages | `prahari_blocklist_entries`, `prahari_outcomes_dlq_total` |

Every time-series panel shows an **annotation** (a vertical line) whenever `prahari_ruleset_version` changes, so "the BLOCK rate jumped right after publish 42" is obvious at a glance.

Three things that the panels do on purpose:

- **The time in `rate(x[...])` is `$__rate_interval`**, which Grafana chooses: 20 seconds when you look at a few minutes, more when you look at a week.
- **Colors belong to things, not to positions.** `BLOCK` is always red, shard 3 always has the same color, also when a filter hides the others.
- **Never two scales in one panel.** That is why heap and GC pauses are two panels: with two scales, lines cross for no reason.

### 5.2 "Prahari: Shards & Journal" dashboard

The second screen, for digging into *why* the overview looks bad.

| # | Panel | Shows | Built from |
|---|---|---|---|
| 1 | Queue depth per shard | One line per shard, as % of capacity, 80% line | `prahari_shard_queue_depth / prahari_shard_queue_capacity` |
| 2 | Messages per second per shard | One line per shard. Lines should overlap; one high line means a hot key | `rate(prahari_shard_messages_total[...])` |
| 3 | Shard service time | p99 per shard | `prahari_shard_service_seconds` |
| 4 | Keys per shard | Gauge per shard | `prahari_shard_keys` |
| 5 | Evictions per second | Per shard | `prahari_shard_evictions_total` |
| 6 | Saturations and drops | Distinct saturations, out-of-window drops, late shard replies | the three counters |
| 7 | Journal queue | Depth as % of capacity | `prahari_journal_queue_depth / prahari_journal_queue_capacity` |
| 8 | Group commit batch size | p50, p99 records per batch | `prahari_journal_batch_records` |
| 9 | fsync latency | p50, p99, longest of the last minutes | `prahari_journal_fsync_seconds` |
| 10 | Commit delay | p99, with a 5 ms line (NFR-5) | `prahari_journal_commit_delay_seconds` |
| 11 | Write throughput | MB/s written | `rate(prahari_journal_bytes_written_total[...])` |
| 12 | Disk | Used, free, and a "days until full" estimate | `prahari_journal_disk_*` |
| 13 | Journal errors | Write errors and corrupt records by kind | the two counters |
| 14 | Back-tests (two panels) | Jobs queued/running; replay records per second | `prahari_backtest_*` |
| 15 | Hottest key's share | Per shard, the part of its messages that one key takes | `prahari_hot_key_share{rank="1"}` |
| 16 | Age of the last snapshot | Per shard | `prahari_snapshot_age_seconds` |
| 17 | Snapshot pause, p99 | How long a snapshot held up one message | `prahari_snapshot_pause_seconds` |
| 18 | Snapshots and backfills since the start | Stat: good and failed ones | `prahari_snapshots_total`, `prahari_backfill_duration_seconds` |


---

## 6. Alerts

An **alert** is a rule that Prometheus checks continuously, such as "p99 latency above 5 ms for 5 minutes". When it's true, the alert **fires**.

- **Severity `critical`** means "act now: users or data are affected".
- **Severity `warning`** means "look at it soon: something is degrading".
- **`for: 5m`** means the condition must stay true for 5 minutes before firing. This stops alerts flapping on short blips.

The rules are in [`deploy/prometheus/alerts.yml`](../deploy/prometheus/alerts.yml), which is also the place to read the exact expressions. Firing alerts are at the top of the Overview dashboard and at http://localhost:9091/alerts. Nothing sends them to a phone: that would be one more program (Alertmanager), and nobody is on call.

**Alerts are tested like code.** [`alerts-test.yml`](../deploy/prometheus/alerts-test.yml) plays made-up metrics to every rule and checks when it fires, when it does not, and what it says. CI runs it on every push. In the [game day](#9-game-day) every alert also fired for a real reason.

| Alert | Fires when | For | Severity | Runbook |
|---|---|---|---|---|
| **PrahariDown** | Prometheus can't read the metrics | 1m | critical | §8.5 |
| **LatencyP99High** | p99 of the last 5 minutes above 5 ms | 5m | warning | §8.1 |
| **LatencyP99NearDeadline** | the same above 15 ms | 2m | critical | §8.1 |
| **FallbackRateHigh** | more than 1% fallbacks in the last 5 minutes | 5m | critical | §8.2 |
| **ShardQueueNearFull** | a shard's queue is more than 80% full | 1m | warning | §8.2 |
| **ShardHangs** | the thread of a shard has given no sign of life for more than 0.5 s | 0m | critical | §8.2 |
| **BlockReviewRateSpike** | `BLOCK` and `REVIEW` have more than twice their usual share, and more than 2% | 5m | critical | §8.4 |
| **ShadowRuleMatchSpike** | a shadow rule matches more than 3 times its usual share, and more than 1% | 10m | warning | §8.4 |
| **JournalFsyncSlow** | p99 of an fsync above 20 ms | 5m | warning | §8.3 |
| **JournalBacklog** | the journal's queue is more than half full | 1m | critical | §8.3 |
| **JournalWriteErrors** | a write failed in the last 5 minutes | 0m | critical | §8.3 |
| **JournalDiskFillingUp** | the disk will be full in 24 hours if it goes on like in the last 6 hours, and also if it goes on like in the last hour | 30m | warning | §8.3 |
| **JournalCorruption** | the last start found damage in the middle of a file | 0m | critical | §8.7 |
| **RecoveryTooSlow** | the last start took more than 60 s | 0m | warning | §8.5 |
| **SnapshotsFailing** | a snapshot failed in the last 15 minutes | 5m | warning | §8.9 |
| **PostgresUnreachable** | Postgres doesn't answer | 1m | warning | §8.10 |
| **OutcomeFeedSilent** | there were outcomes in the last 6 hours, but none for 10 minutes, and payments go on | 5m | warning | §8.11 |

**Notes on the thresholds:**

- **5 ms** is the NFR-1 target. **15 ms** leaves a little room before the 20 ms time limit, after which every request becomes a fallback.
- **1% fallbacks**: each fallback is a decision made *without* rules. 1 in 100 is already a lot of unchecked payments.
- **80% queue** gives warning before load shedding (FR-9) starts at 100%. A gauge read every 5 seconds can miss short bursts, so fallbacks with `reason="overload"` are the ground truth for "queues were actually full".
- **0.5 s without a sign of life**: normal is at most some 10 ms. A garbage collection or a busy computer doesn't take that long.
- **20 ms fsync**: with a 5 ms group-commit interval, an fsync four times longer means the crash-loss window (NFR-5) is effectively four times bigger.
- **`predict_linear`** fits a straight line to the last 6 hours of free disk and asks "will free space hit zero within 24 hours?" The same question for the last hour makes the alert end soon after somebody has made room. With 6 hours alone it went on for up to 80 minutes, because the line still remembered the loss.
- **60 s recovery** is NFR-8. The alert only looks at the first 10 minutes after a start. Otherwise it would fire until the next one.

**What is "usual"?** Two alerts compare a share with the one of the last 6 hours: "how many of the decisions were `BLOCK` or `REVIEW`", and "how many of the decisions did this shadow rule match". Shares, not numbers per second, because more payments are no reason for an alarm.

- The first plan compared the *rate* of a shadow rule with `rate(...[6h])`. That divides by 6 hours even if the server has only run for 2, so the "usual" rate was three times too low and every healthy shadow rule fired. The tests found it. Now a recording rule stores the share, and `avg_over_time` takes the hours that there are. A new rule therefore needs no exception.
- A live rule with a partial rollout counts as shadow for the payers outside of it (FR-36). Going from 100% to 10% would look like a spike of its shadow matches, so `ShadowRuleMatchSpike` leaves live rules out.
- If the share was high for hours, it becomes the usual one, and the alert ends by itself. It says "something changed", not "all is well again".

---

## 7. Health checks

The admin API's `GET /api/v1/health` endpoint (port 8080, no API key; [05 API spec](05-api-spec.md#h1-health) H1) reports:

| `status` | Meaning |
|---|---|
| `STARTING` | Startup recovery is running. The decision port (9090) is not open yet ([design §13](03-design-doc.md#13-crash-recovery)). |
| `UP` | Recovery finished, rule set and profiles loaded, decision port open, journal writer keeping up. |
| `DEGRADED` | Decisions are still served, but the journal writer is more than 1 s behind, a shard hangs, or Postgres is unreachable. If the writer stops, its queue fills and requests become `overload` fallbacks. |
| `DOWN` | Decisions can't be served. |

Only the `prometheus` actuator endpoint is exposed. All others are turned off (see [12 Security](12-security-and-privacy.md)).

---

## 8. Runbook

**How to use this section:** find the problem that matches what you see. Each entry has **symptoms** (what alerted or what you noticed), **check** (in order, from most to least likely cause), **fix**, and **confirm** (how you know it worked). The admin API endpoints named here are specified in [05 API spec](05-api-spec.md). Failure behaviour is described in more depth in [07 Failure modes](07-failure-modes.md).

**First step for every problem:** open the Overview dashboard and note the time it started. Then check whether a rule-set publish, a profile reload or a back-test started at that moment (look at the annotations and `prahari_backtest_jobs`). Most incidents follow a change.

### 8.1 Latency spike

**Symptoms:** `LatencyP99High` or `LatencyP99NearDeadline` fires. p99 on the Overview dashboard is above 5 ms.

**Check:**

1. **Engine or network?** Compare end-to-end latency with engine latency. If engine latency is fine, the slowdown is in gRPC, serialization or the machine (go to step 5).
2. **GC pauses:** look at `jvm_gc_pause_seconds`. Long pauses line up exactly with latency spikes. Check allocation rate (`jvm_gc_memory_allocated_bytes_total`): a jump means something started allocating on the hot path.
3. **One slow shard?** On the Shards dashboard, compare service time and messages per second per shard. One shard far above the others means a hot key (V1: note it; V2: §14.2 of the design).
4. **New rules:** did a publish add many rules or new counters right before the spike? More counters means more shard work per request.
5. **CPU:** is CPU near 100%? On a laptop, is the load generator or a back-test competing with the shards? (`prahari_backtest_jobs{state="running"}`.)
6. **Journal:** the response doesn't wait for fsync, but a full journal queue turns new requests into `overload` fallbacks. Check `prahari_journal_queue_depth` against `prahari_journal_queue_capacity`.

**Fix:**

- Bad publish: roll back to the previous rule-set version through the admin API rollback endpoint (FR-35). It takes effect immediately (FR-34).
- Back-test competing for CPU: cancel the job, or run back-tests at a quieter time.
- GC: take a JFR recording (`jcmd <pid> JFR.start duration=60s filename=prahari.jfr`) and look for allocation on the hot path. Fix the code; the NFR-7 test should then catch it in future.
- CPU-bound with no other cause: the machine is at capacity. Lower the load, or restart with more shards if there are spare cores (recompute handles a changed shard count, [design §8](03-design-doc.md#8-exact-replay-the-per-shard-sequence-trick)).

**Confirm:** p99 back under 5 ms for 15 minutes.

### 8.2 Many fallbacks

**Symptoms:** `FallbackRateHigh` or `ShardHangs` fires. Possibly `ShardQueueNearFull` too.

**What else fires with it, and is not a problem of its own:** `BlockReviewRateSpike`, because the fallback answer for payments above ₹2,000 is `REVIEW`. `OutcomeFeedSilent`, because an outcome waits for its shard. `LatencyP99NearDeadline`, but only for the first seconds: once the queue is full, fallbacks are answered at once and p99 looks *better* than usual.

**Check:**

1. **Which reason?** Split `prahari_fallbacks_total` by `reason`.
   - `overload` → queues are full: too much traffic, or one shard is too slow (step 2).
   - `timeout` → shards answer, but too late: slow shards, GC pauses or CPU starvation (go through §8.1).
2. **Which shard?** Queue depth and messages per second per shard. All shards high → overall overload. One shard high → hot key.
3. **Traffic jump?** Compare decisions per second with normal. Also check `prahari_idempotency_hits_total`: callers retrying timed-out requests can double the load (a "retry storm").
4. **Does a shard hang?** `prahari_shard_heartbeat_age_seconds` is above 0.5 for one shard, its queue only grows, and health says `DEGRADED`. Take a thread dump (`jcmd <pid> Thread.print`) and look at `prahari-shard-<n>`: it says where the thread is stuck.
5. **Time limit:** was it lowered in the last rule-set publish (FR-10)? A time limit set too low turns normal requests into timeouts.

**Fix:**

- Time limit too low after a publish: roll back the rule set, or publish with the correct time limit.
- Retry storm: ask the caller to back off. Prahari's idempotency makes retries safe, but not free.
- A shard hangs: keep the thread dump, then restart. Nothing else gets the thread going again, and nearly every payment touches that shard sooner or later. The counters come back from the journal.
- Real overload: reduce traffic, or restart with more shards.
- Temporary relief: raising the time limit through a publish reduces `timeout` fallbacks, but it makes every slow payment slower. Use only briefly and write down why.

**Confirm:** fallback rate under 0.1% for 15 minutes. Queue depth back near zero.

**Why this matters:** during fallback, small payments (≤ ₹2,000) are allowed with no rule checks (FR-8). A fraudster who could cause fallbacks on purpose could slip small payments through. Treat a high fallback rate as a security concern too (see [12 Security](12-security-and-privacy.md)).

### 8.3 Journal disk filling or journal slow

**Symptoms:** `JournalDiskFillingUp`, `JournalFsyncSlow`, `JournalBacklog` or `JournalWriteErrors` fires. The "days until full" panel is low.

**Check:**

1. **Write rate:** `rate(prahari_journal_bytes_written_total[1h])`. Has it grown? More traffic, or bigger records (each shadow rule and counter adds facts to every record)?
2. **Retention working?** Look for `journal_segment_deleted` log lines every hour. `prahari_journal_segments` should hover around 168 (7 days × 24 hourly segments). Far more means old segments aren't being deleted.
3. **Leftover files:** benchmark runs at 5,000 requests per second write far more journal than normal use. Did a benchmark write into the main journal folder?
4. **Disk health:** if fsync is slow but the write rate is normal, the disk itself is slow or busy (another process, antivirus scanning, a synced folder).

**Do the maths:** disk per day ≈ bytes per record × records per second × 86,400. For example, at about 400 bytes per record ([06 Data and storage](06-data-and-storage.md) §3.6) and 5,000 requests per second, that's 2 MB/s, or about **173 GB per day**. Keep long runs at modest rates (a full day at 1,000 req/s is already about 35 GB), and keep benchmark journals in a separate folder that you delete afterwards.

**Fix:**

- Retention not running: fix it and restart. Meanwhile, delete segments by hand, but only segments **older than 24 hours** (newer ones are needed for crash recovery, FR-44) and not used by a running back-test. **Never delete the segment currently being written.**
- Retention too long for the disk: lower the retention setting. Back-tests can then only look back that far.
- Write errors (disk full): free space first. What Prahari does with decisions while the journal can't write is defined in [07 Failure modes](07-failure-modes.md).
- Slow disk: move the journal to a faster local disk. Don't put the journal inside a cloud-synced folder (OneDrive, Dropbox), because the sync client competes for the disk and may lock files.

**Confirm:** free space stable or rising; fsync p99 under 20 ms; write errors not increasing.

### 8.4 A bad rule was published

**Symptoms:** `BlockReviewRateSpike` or `ShadowRuleMatchSpike` fires, or analysts or callers report many honest payments blocked or challenged. The Overview "Action mix" panel jumps at a publish annotation.

**Check:**

0. **Does `FallbackRateHigh` fire too?** Then it is no rule. Go to §8.2 first.
1. **What changed?** `prahari_ruleset_version` changed at the same time. Find the publish in the audit log (`event":"audit"`, action `publish`): who published, which version, what was the previous version.
2. **Which rule?** "Top live rules" panel. One `rule_id` usually dominates.
3. **Is it a cold counter?** Check `prahari_ruleset_cold_counters`. A rule like `count(user, 24h) == 0` ("first payment today") matches *everyone* right after publish, because a brand-new counter starts empty ([design §10](03-design-doc.md#10-rules-lifecycle-and-hot-swap)). Somebody sent `skipBackfill`, or edited a rule that was `LIVE` already. A backfill (`POST /api/v1/backfills`) repairs it.

**Fix (in this order):**

1. **Roll back first, investigate second.** Call the admin API rollback endpoint with the previous rule-set version (FR-35). New requests use the old rule set immediately (FR-34). No restart needed.
2. Move the bad rule from `LIVE` back to `SHADOW` (or `DISABLED`).
3. Back-test the rule over the affected time window (FR-42) to see how many decisions it changed and how many were honest (simulator labels).
4. Find the affected decisions in the journal: decisions with that rule-set version whose reason codes include the bad rule ID.
5. Write a short post-incident note: what happened, how long, how many payments affected, and what would have caught it earlier.

**If it is `ShadowRuleMatchSpike`:** nothing is blocked, so there is no hurry and nothing to roll back. Either the traffic changed, which is what the alert is for, or the rule is new and its counter is still filling. A rule like `count(device, 1h) >= 5` matches nobody in its first minutes and more and more in its first hour. A backfill ends that.

**Prevention:** every new rule should spend time in `SHADOW` (24 hours if it uses a new counter), and its back-test result should be reviewed before going `LIVE`.

**Confirm:** action mix back to normal; the bad rule's live match rate is zero.

### 8.5 Slow startup or slow recovery

**Symptoms:** `RecoveryTooSlow` fires, or Prahari takes a long time to accept connections after a restart. Health shows `STARTING`. Callers get "connection refused" and use their own fallback.

**Check:**

1. **Which phase?** `prahari_recovery_duration_seconds` by `phase`, or the `recovery_phase_done` log lines. Usually it's `replay`.
2. **How much journal?** `prahari_recovery_records_replayed`. Was traffic higher than usual in the last 24 hours (for example, a benchmark)? NFR-8's 60 s target assumes about 5 million decisions in 24 hours.
3. **Is it reading only 24 hours?** Recovery only needs the last 24 hours of segments (FR-44), even though retention keeps 7 days. Check the log for which segments were opened.
4. **Corruption:** look for `journal_corruption` errors (§8.7).
5. **Postgres:** the `rules` or `profiles` phase is slow if Postgres is slow to start or the profile table is huge.
6. **Disk:** replay is a sequential read. A slow or busy disk (or a cloud-synced folder) slows it down.

**Fix:**

- High-rate journal from a benchmark: keep benchmark journals separate (§8.3).
- Postgres not ready: start Docker Compose first and wait for Postgres to be healthy.
- Real growth in traffic: this is the problem V2 snapshots solve (FR-45, NFR-9). Recovery then loads the latest snapshot and replays only the journal after it.

**Confirm:** `prahari_recovery_duration_seconds{phase="total"}` under 60 on the next restart; the recovery test passes.

### 8.6 Memory growth

**Symptoms:** `jvm_memory_used_bytes{area="heap"}` keeps climbing over hours, after GC, toward the 2 GB limit (NFR-6). Eventually `OutOfMemoryError`.

**Check:**

1. **Counter keys:** `prahari_shard_keys`. Should level off once the 24-hour window is full. Still climbing after a day → eviction isn't working. Check `prahari_shard_evictions_total` is above zero (FR-20).
2. **New counter types:** did a publish add a pair counter (`user→payee`) or a distinct counter? Pair counters can create many more keys than single-entity counters. Distinct counters hold sets of up to 10,000 values per key (FR-21).
3. **Idempotency cache:** `prahari_idempotency_cache_entries` should level off near request rate × 10 minutes. Steady growth means entries don't expire.
4. **Metrics leak:** a bug that creates meters with an unbounded label (§2.3). Check how many lines `/actuator/prometheus` returns. Thousands of new lines is a sign.
5. **Heap dump:** if none of the above explains it, take one: `jcmd <pid> GC.heap_dump prahari.hprof`, and open it in a heap analyser (for example Eclipse MAT) to see which objects dominate. Heap dumps contain payment data; delete them after use.

**Fix:**

- Eviction broken: fix and restart (recovery rebuilds only the last 24 hours, so the restart itself clears stale keys).
- A rule that needs too many keys: move it to `SHADOW` or `DISABLED` and publish. Prahari only keeps counters that active rules use (FR-19), so the counter stops being maintained. Its existing memory is freed as keys go idle and get evicted.
- Metrics leak: remove the bad label.
- Genuine growth in users: raise the heap limit and record the new measurement in the [benchmark plan](09-benchmark-plan.md).

**Confirm:** heap after GC flat over several hours; keys per shard flat.

### 8.7 Journal corruption found

**Symptoms:** `JournalCorruption` fires, or startup logs `journal_corruption` (a bad record in the *middle* of a segment).

**Background:** a half-written record at the very *end* of the last segment after a crash is normal. It's skipped with a WARN (`torn_tail`, FR-39). A bad record in the *middle* is different: it means the disk or file was damaged ([design §9](03-design-doc.md#9-the-journal)).

**Check:** which segment and offset (from the log line). Was the disk full or the machine powered off hard? Is the file inside a synced folder that may have been rewritten?

**Fix:** copy the damaged segment somewhere safe for analysis. Recovery behaviour for mid-file corruption is defined in [07 Failure modes](07-failure-modes.md). Counters rebuilt without the damaged records will be slightly low; for risk counters this is acceptable for a short while. Back-tests over that hour should be treated as unreliable.

**Confirm:** next startup reports no `mid_file` corruption.

### 8.8 Back-test slows live traffic

**Symptoms:** latency rises whenever a back-test job runs (FR-43 says it shouldn't, noticeably).

**Check:** `prahari_backtest_jobs{state="running"}` lines up with latency. CPU near 100%? Is the back-test worker thread really low priority? Is it reading the journal from the same slow disk the writer is using?

**Fix:** cancel the job. Run long back-tests when traffic is low. If it keeps happening, record it in the benchmark plan and consider limiting the worker's replay speed.

**Confirm:** latency unchanged while a back-test runs.

### 8.9 Snapshots fail

**Symptoms:** `SnapshotsFailing` fires. Decisions are not affected: the only damage is that the next start has to replay more of the journal, a whole day in the worst case (§8.5).

**Check:** the log line `snapshot_failed` has the reason. Usually it is the folder `snapshots` in the data directory: the disk is full (§8.3), or the folder may not be written.

**Fix:** remove the reason. The next try comes within 5 minutes and needs no restart. **Don't restart before a snapshot worked,** unless you must.

**Confirm:** `prahari_snapshots_total{result="written"}` rises again, and `prahari_snapshot_age_seconds` drops below 5 minutes for every shard that gets events.

### 8.10 Postgres doesn't answer

**Symptoms:** `PostgresUnreachable` fires. Health says `DEGRADED`. Admin calls answer `503`.

**Background:** decisions go on, with the rules and profiles in memory ([07](07-failure-modes.md) FM-PG-2). Two things don't: rules can't be changed, *not even rolled back*, and confirmed frauds wait in Kafka, because the blocklist is saved in Postgres first.

**Check:** does Postgres run (`docker compose ps`)? Does it accept connections (`pg_isready`)? Is its disk full?

**Fix:** start Postgres. **Don't restart Prahari meanwhile:** it can't start without Postgres, and then nobody decides.

**Confirm:** `prahari_postgres_up` is 1 within seconds. Prahari reconnects by itself.

### 8.11 No outcomes any more

**Symptoms:** `OutcomeFeedSilent` fires. "Outcomes per second" on the Overview is 0 while payments go on.

**Why it matters:** rules with `chargeback_count` or `payee.blocklisted` still run, but they don't learn anything new. Nothing else shows that.

**Check:**

1. **"Outcomes waiting" grows:** Prahari doesn't read. Is Postgres away (§8.10)? Then a confirmed fraud holds up the feed on purpose, and the log has `blocklist_not_saved`.
2. **It stands still, also at 0:** Prahari can only see new messages if Kafka answers. So either Kafka is away (the log has `outcome_feed_waits` after some 10 seconds without a message), or nobody sends. Look at the topic `payment-outcomes`.
3. **A shard hangs** (§8.2): the feed waits for it.
4. **"Refused outcomes" rises:** messages come, but can't be used. The log says why, and they are in `payment-outcomes.dlq`.

**Fix:** bring back what is missing. Prahari goes on where it stopped, and late outcomes count in the window in which they happened (FR-55). No restart.

**Confirm:** outcomes per second above 0, "Outcomes waiting" back near 0.

---

## 9. Game day

A **game day** is a rehearsal: break the system on purpose and see whether the alerts and the runbook do what they promise. This one was on 2026-12-30, in three rounds, on the reference laptop, with the real server, 1,000 simulated payments per second and their outcomes through Kafka.

**One thing was not real: the time.** Many alerts wait for minutes and compare with hours. For the rehearsal, all durations in `alerts.yml` were divided by 5, and Prometheus read the metrics every 5 seconds as usual. So the seconds below are not what an operator would see. That the real durations are right is what the tests with made-up metrics are for (§6).

![The alerts of the second round. Each bar is one alert, from when it fires until it ends.](images/game-day-alerts.png)

| Problem | How it was caused | What fired | Fired after | Ended after the fix |
|---|---|---|---|---|
| A bad rule | Published `txn.amount > 5000` as `BLOCK` | `BlockReviewRateSpike`: 28% of the payments blocked | 69 s | 41 s after the rollback |
| Bots | 400 payments per second from 1,000 users | `ShadowRuleMatchSpike` for the rule that watches them | 145 s | about 80 s |
| A shard hangs | A debugger froze the thread of shard 0 | `ShardHangs`, then `ShardQueueNearFull`, `FallbackRateHigh` (47% of the decisions) and for a moment `LatencyP99NearDeadline` | 5 s, 64 s for all | 54 s |
| A shard is slow | The debugger froze it 10 times per second for a moment | `LatencyP99NearDeadline`, `LatencyP99High` | 69 s | 53 s |
| The journal stands still | The debugger froze its thread | `JournalBacklog`; health `DEGRADED` | 36 s | 3 s |
| The journal can't be written | Another program locked the file | `JournalWriteErrors`; the journal went on in a new file | 5 s | 56 s |
| A slow disk | Four programs wrote as fast as they could | `JournalFsyncSlow` (100 ms), once also `JournalBacklog` | 70 s | 60 s |
| The disk fills up | A program wrote 8 MB per second | `JournalDiskFillingUp` | 580 s | 169 s |
| Snapshots fail | A file in place of their folder | `SnapshotsFailing` | 86 s | 175 s |
| Postgres is away | Stopped it | `PostgresUnreachable`; publishing answers `503`; 1,000 decisions per second go on | 21 s | 9 s |
| No outcomes | Killed Kafka | `OutcomeFeedSilent`; afterwards all outcomes were counted | 179 s | 19 s |
| Prahari is dead | Killed the process | `PrahariDown` | 18 s | with the restart |
| Damaged journal, slow start | Overwrote 64 bytes in the middle of the last file, and a debugger held the recovery for a minute | `JournalCorruption` and `RecoveryTooSlow` | with the first scrape | — |

So every alert has fired for a real reason, and what the runbook says about it was compared with what happened. Not rehearsed: §8.6 (memory growth) and §8.8 (back-test), which have no alert. Experiment 10 in the [benchmark plan](09-benchmark-plan.md) covers the back-test.

### What was wrong

This is why one does it. All of it had tests, and none of the tests had asked these questions.

| Found | Why | Now |
|---|---|---|
| **A frozen shard was invisible.** Half of all decisions were fallbacks, `ShardHangs` was silent, the heartbeat was 0 and health said `UP`. | The "heartbeat" was the time spent on the *current message*. The test froze the thread inside a message. The debugger froze it between two, and then it had no current message. | The thread gives a sign of life in every round, also when it has nothing to do. Its age is the heartbeat. Health looks at it, too. |
| **Nobody said that Kafka was gone.** The runbook said to look for `outcome_feed_waits` in the log. It wasn't there. | A Kafka client that has been connected hides a lost connection: asking for messages returns none, as if nobody had paid. The line was only written if Kafka was away at the *start*. | After 5 seconds without a message, Prahari asks Kafka a question that needs an answer. |
| **`JournalDiskFillingUp` didn't stop** after the disk had been cleared. | The forecast looks at 6 hours and remembers the loss, for up to 80 minutes in a calculation with real durations. | The last hour must agree. |
| **The panel "Alerts" was empty.** The bars were there, but white. | A colour setting that worked for numbers and not for bars. No test looks at a dashboard. | Fixed, and seen in the picture above. |
| **One problem fires five alerts.** With a frozen shard, `BlockReviewRateSpike` sends people to look for a bad rule. | Fallbacks answer `REVIEW` for big payments. | §8.2 lists what else fires. §8.4 begins with the question whether fallbacks fire too. |
| **A healthy new shadow rule fired `ShadowRuleMatchSpike`.** | Its counter was one minute old and still filling. | §8.4 explains it. The alert stays: it can't know the reason, and a backfill ends it. |

`JournalDiskFillingUp` also fired twice when nobody had touched the disk. With durations divided by 5 it judges a few minutes of a laptop that writes other things as well.

---

## Decisions made in this document

1. **No distributed tracing.** Metrics + structured logs + the journal cover a single-process system.
2. **`prahari-core` doesn't depend on Micrometer.** It exposes numbers through a small stats interface; `prahari-server` binds them to Micrometer. Shard threads only update single-writer fields or pre-registered meters.
3. **Explicit histogram buckets** (listed in §2.6) instead of Micrometer's large default set, with edges at 500 µs, 5 ms and 20 ms so alerts line up with the NFR targets and the time limit.
4. **Extra metrics beyond the requested list**, needed by the alerts and runbook: late shard replies, idempotency conflicts and cache size, decision errors, queue capacities, journal commit delay, disk used/free, segment count, write errors, corrupt records, cold counters, profile counts, admin auth failures, shard sequence.
5. **"Journal lag" (NFR-10)** is measured as `prahari_journal_commit_delay_seconds` (hand-off to fsync done) plus journal queue depth.
6. **Hot keys are labelled by rank (1 to 3), not by key**, to avoid high cardinality. The admin API names the keys. They are not logged, because a log line lives longer than anyone needs to know them.
7. **Logs:** JSON lines to stdout and a rolling file under `logs/`; plain text in the `dev` profile. Audit events use a separate logger named `prahari.audit`.
8. **Fallback summaries and repeated errors are logged at most once every 10 seconds.** Shard threads never log.
9. **A journal inspect command** (print a decision by `requestId` or sequence number) is built as part of M5, because the runbook relies on it.
10. **Alerts live in `deploy/prometheus/alerts.yml`** and are viewed in Prometheus/Grafana. Alertmanager is optional.
11. **Prometheus scrapes every 5 seconds.**
12. **Only the `prometheus` actuator endpoint is exposed.** Health is the admin API's `GET /api/v1/health` ([05 API spec](05-api-spec.md) H1), which reports `STARTING` during startup recovery.
13. **Journal queue full or disk full:** requests get `FALLBACK_OVERLOAD` and no record is silently dropped. This is decided in the [design doc §11](03-design-doc.md#11-time-limit-fallback-and-load-shedding) and [07 Failure modes](07-failure-modes.md); this document provides the metrics to see it.
