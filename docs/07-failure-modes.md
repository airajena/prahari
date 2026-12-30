# 07 · Failure modes

> **What is this document?**
> A list of the ways Prahari can break, and for each one: what happens, how we notice, what Prahari does on its own, how bad it is, which test proves it, and which requirements it protects.
> Engineers call this a **failure modes analysis**, or **FMEA** (Failure Mode and Effects Analysis, a method from reliability engineering: go part by part, ask "how can this fail, and what then?"). Some teams call it a **"what-if" doc** or a **pre-mortem**: imagine the system has already failed, then work out why.

| | |
|---|---|
| **Status** | Draft v1 |
| **Owner** | Aira Jena |
| **Last updated** | 2026-12-24 |
| **Builds on** | [03 Design doc](03-design-doc.md), [06 Data and storage](06-data-and-storage.md) |
| **Feeds into** | [08 Test plan](08-test-plan.md) (every row needs a test), [11 Observability](11-observability.md) (every row needs a metric or log) |

---

## 1. How to read this document

Each area has one table. The columns are:

| Column | Meaning |
|---|---|
| **ID** | `FM-<area>-<n>`. Tests and code comments can point to it. |
| **Failure** | What goes wrong. |
| **What happens** | The effect, if Prahari did nothing special. |
| **Detected by** | The metric or log line that shows it. Proposed metric names; [11 Observability](11-observability.md) owns the final list. |
| **Prahari does** | The automatic response. "Nothing" is sometimes the right answer, and says so. |
| **Impact** | Effect on **correctness** (wrong decisions, wrong counters, lost data) and **latency**. |
| **Test** | The test that proves the behaviour. Test names are proposals; [08 Test plan](08-test-plan.md) owns them. |
| **Reqs** | Requirement IDs from [02 Requirements spec](02-requirements-spec.md). |

After each table, a **blast radius** note says how far the damage can spread. Section 15 ranks the worst risks.

---

## 2. The rules Prahari follows when something breaks

Every row below is an application of one of these six rules. If you remember only this section, you can work out most rows yourself.

1. **Never hold a payment past the time limit.** When in doubt, give the fallback answer now (FR-7 to FR-9, NFR-3).
2. **The decision path depends only on memory.** No Postgres, no disk wait, no network call between "request in" and "decision out". So those can fail without stopping decisions.
3. **Configuration changes are all or nothing.** A rule set or profile set is either fully swapped in or not at all (FR-5, FR-23, FR-33).
4. **The journal is the truth; memory is a cache.** If memory can't be trusted, throw it away and rebuild from the journal (FR-44).
5. **Crash rather than limp, when state is broken.** A process that might be counting wrong should restart and recover, not keep going. (Engineers call this "crash-only" design.)
6. **Fail loudly.** Every automatic action has a metric and a log line. A silent fallback is a hidden bug.

---

## 3. Requests

| ID | Failure | What happens | Detected by | Prahari does | Impact | Test | Reqs |
|---|---|---|---|---|---|---|---|
| FM-REQ-1 | Caller retries a request while the first copy is still being decided | Two handlers for one `requestId` | `prahari_idempotency_hits_total` | The second finds the first one's future in the cache and waits for it. One evaluation, same answer for both. | None. Counters touched once. | `ConcurrentDuplicateTest` (concurrency, 1,000 duplicate pairs) | FR-11, FR-12 |
| FM-REQ-2 | **Duplicate `requestId` with a different payload** (for example a different amount) | A caller bug, or a replay attack, reusing an ID | `prahari_idempotency_conflicts_total`; WARN log with the `requestId` | Compare the request fingerprint with the cached one ([06](06-data-and-storage.md) §5). Different → return an idempotency-conflict error (exact gRPC status in [05 API spec](05-api-spec.md)). No counters touched, no journal record. Works after a restart too, because fingerprints are rebuilt from the journal. | None. The caller must fix its bug. | `IdempotencyConflictTest` (unit + after-restart variant) | FR-11, FR-13 |
| FM-REQ-3 | **Shard queue full** (traffic spike, or one shard is slow) | Without a limit, requests would wait forever and memory would grow | `prahari_fallbacks_total{reason="overload"}`, `prahari_shard_queue_depth{shard}` | Return the fallback at once with `FALLBACK_OVERLOAD` (load shedding). Messages already accepted by *other* shards still apply: the attempt did happen there. The journal record lists only the shards that accepted, and is written once they have all replied, so recompute stays exact. A request rejected before any message was queued touches nothing ([03 Design doc](03-design-doc.md) §11). | Latency: fast answer. Correctness: fallback decision instead of a real one; counters on the full shard miss that attempt. | `OverloadTest` (load test at 3× capacity; assert no response later than limit + 1 ms) | FR-9, NFR-3, FR-41 |
| FM-REQ-4 | Malformed request (missing `requestId`, negative amount, ID longer than 64 characters; full rules in [05 API spec](05-api-spec.md) §2.2) | Bad data could reach counters or the journal | `prahari_decision_errors_total{code="INVALID_ARGUMENT"}` | Reject with `INVALID_ARGUMENT` before stamping a sequence number. Nothing counted, nothing journaled. | None. | `RequestValidationTest` (unit, table of bad inputs) | FR-1 |
| FM-REQ-5 | Caller gives up early (its own timeout is shorter, or it cancels) | The answer arrives after nobody is listening | `grpc_server_cancelled_total` (gRPC metric) | Finish the decision anyway, journal it and cache it. The attempt happened; a retry will get the cached answer. | None. | `DecisionApiTest` | FR-11, FR-18 |

**Blast radius:** one request. Overload affects every request touching the full shard, but only for as long as it stays full, and each one still gets an answer within the time limit.

---

## 4. Shards

| ID | Failure | What happens | Detected by | Prahari does | Impact | Test | Reqs |
|---|---|---|---|---|---|---|---|
| FM-SHD-1 | **Shard thread dies** (an `Error` escapes, such as `StackOverflowError`) | That shard's counters can no longer be read or updated; its state can't be trusted | Thread's uncaught-exception handler; FATAL log; `prahari_shard_alive{shard} = 0`; health check DOWN | Mark the shard dead. Requests touching it, including those already waiting, get `FALLBACK_OVERLOAD` at once (no 20 ms wait). Flush the journal, then **exit the process** (rule 5). Records still waiting for a reply from the dead shard are written during the flush with `shardSeq = -1` for that shard (flag `SHARD_SEQ_UNKNOWN`, [06](06-data-and-storage.md) §3.5). This is the only case where a record lacks a shard's sequence number: a live shard that accepted a message always replies. The exit code is 1, so whatever runs Prahari starts it again; recovery rebuilds every shard from the journal. There is no setting to keep running with a dead shard. The same happens when the journal thread dies. | Correctness: up to ~60 s of fallback-only answers (recovery time, NFR-8) plus the usual ~5 ms of unjournaled events. Latency: callers see errors during restart and use their own fallback. | `DecisionEngineThreadedTest`, `ShardLayoutAndFailureTest` (fault injection: throw an `Error` inside the loop), `ServerCrashTest` (the same in a real server process: exit code 1, and a restart has the counters) | FR-9, FR-44, NFR-5 |
| FM-SHD-2 | **Shard thread hangs** (an infinite loop bug, or stuck waiting) | Its queue stops draining | `prahari_shard_heartbeat_age_seconds{shard}`: time since its last sign of life; alert above 0.5 s; health `DEGRADED` | Requests wait until the deadline → `FALLBACK_TIMEOUT`; once the queue is full → `FALLBACK_OVERLOAD`. **Not built yet:** if stuck for more than 10 s, write a thread dump to the log, then treat as dead (FM-SHD-1). | Latency: requests touching that shard take the full time limit until its queue fills, then answer at once. Correctness: fallbacks only. | `LifecycleTest`, `ShardStatsTest` (fault injection: block the loop with a latch), and the [game day](11-observability.md#9-game-day) | FR-7, FR-9, NFR-3 |
| FM-SHD-3 | **Slow shard** (one shard does more work than others: a giant distinct set, more keys) | Requests touching it get slower; tail latency rises | `prahari_shard_service_seconds{shard}` histogram, queue depth per shard, p99 by shard on the dashboard | Nothing special. Deadline and fallback protect callers. V2 hot-key splitting helps when one key causes it (FM-SHD-4). | Latency: higher p99. Correctness: more timeouts → more fallbacks. | `SlowShardTest` (inject a 2 ms delay per message on one shard; check deadline holds) | FR-7, NFR-1, NFR-3 |
| FM-SHD-4 | **Hot key** (one giant payee gets a large share of all traffic) | Its shard becomes the bottleneck | V1: per-shard queue depth is uneven. V2: top-K heavy-key table → `prahari_hot_key_share` (FR-56) | V1: nothing beyond fallback. V2: a payee named in `prahari.split-payees` has a part on every shard, and the parts tell each other their sums every 10 ms; distinct payers read as saturated, and rules skip saturated payees ([03 Design doc](03-design-doc.md) §14.2). | Latency: higher on one shard. Correctness: with a split, count and sum of the other parts are some 10 ms late; after a crash, the last of them can be missing. | `HotKeysTest`, `SplitPayeesTest`, `HotKeyApiTest`; load test `run.sh hotkeys` | FR-56, FR-57, FR-21 |
| FM-SHD-5 | Exception while handling one message (a bug, such as an array index error) | If the update was half done, the shard's state is now wrong | `prahari_shard_errors_total{shard}`; ERROR log with stack trace | The loop catches `Exception` per message, replies "error" to that request (→ `FALLBACK_OVERLOAD`; that shard counted nothing, so the record does not list it) and continues. To keep state safe, every update **works out all array positions first, then writes**, so an exception can only happen before any write. If an error ever happens after a write began, that is treated as FM-SHD-1. | Correctness: one fallback answer. Latency: none. | `ShardMessageErrorTest` (unit: poison message, then check state equals reference) | FR-41, NFR-4 |
| FM-SHD-6 | Bug in the hand-written MPSC queue (a message lost or delivered twice) | Silent counter errors; the worst kind | Determinism test fails; property test against JCTools fails; lost messages show up as request timeouts | Nothing at runtime. Prevention: stress tests. Safety net: `prahari.shard.queue=jctools` switches to the reference queue without code changes ([03 Design doc](03-design-doc.md) §17). | Correctness: wrong counters. | `MpscQueueStressTest` (jcstress-style, many producers, check every message seen once) | NFR-4, FR-41 |

**Blast radius:** one shard holds about 1/N of all keys, but almost every request touches 2 to 4 shards. So **one bad shard affects most requests**, not 1/N of them. That's why a dead shard restarts the whole process rather than trying to limp along.

---

## 5. Journal and disk

| ID | Failure | What happens | Detected by | Prahari does | Impact | Test | Reqs |
|---|---|---|---|---|---|---|---|
| FM-JRN-1 | **Journal disk full** | Writes fail with an `IOException` | `prahari_journal_write_errors_total`, `prahari_journal_disk_free_bytes`; CRITICAL alert; health DEGRADED | **Never block a decision, never silently drop a record.** Before it gets this far, low-disk emergency mode deletes old segments early, keeping the last 48 h ([06](06-data-and-storage.md) §3.8). If writes still fail, the writer keeps the records and retries every second. Its bounded queue fills, and new requests get `FALLBACK_OVERLOAD` before any counter is touched (FM-JRN-3). When space returns, the writer starts a fresh segment and drains the queue. | Correctness: no record is lost for an event that changed counters. While the queue is full, decisions are overload fallbacks (small payments allowed unchecked, FR-8). A crash during this time loses the queued records, more than NFR-5's 5 ms. Latency: fast answers. | `DiskFullTest` (small tmpfs or a fake file channel that throws) | FR-9, FR-38, NFR-5 |
| FM-JRN-2 | **fsync slow** (disk busy, antivirus, a sync tool like OneDrive) | Records wait longer to become durable | `prahari_journal_fsync_seconds` histogram, `prahari_journal_commit_delay_seconds` (hand-off to fsync done); alert if fsync p99 > 20 ms | Nothing. Responses never wait for fsync ([ADR-005](adr/ADR-005-journal-group-commit.md)). Group commit naturally batches more records per fsync when fsync is slow. If fsync is so slow that the writer queue fills, requests get the overload fallback (FM-JRN-3). | Latency: none for callers. Correctness: the "lost on crash" window grows beyond 5 ms while it lasts, breaking NFR-5 temporarily. | `SlowFsyncTest` (fake channel adds 200 ms to `force()`) | NFR-5 |
| FM-JRN-3 | Journal writer can't keep up (writer queue full) | Handlers would block on the queue, or records would be lost | `prahari_journal_queue_depth` / `prahari_journal_queue_capacity`, `prahari_fallbacks_total{reason="overload"}`; `JournalBacklog` alert | **Never block a request on the journal.** Each request reserves a journal-queue slot at step 3, *before* contacting any shard ([03 Design doc](03-design-doc.md) §3, §11). No free slot → `FALLBACK_OVERLOAD` at once, no counter touched, so there is nothing to journal. A record for an event that changed counters always has its slot, so it is never dropped. | Correctness: counters and journal stay in step. Requests during the backlog get fallbacks. Latency: fast answers. | `JournalBackpressureTest` | FR-9, NFR-3, NFR-5 |
| FM-JRN-4 | **Torn write** (crash while writing the last records) | Last record of the crashed boot's last segment is half-written | On next start: `prahari_journal_corrupt_records_total{kind="torn_tail"}`; INFO log with file and offset | Reader checks length and CRC, finds nothing valid after it, and stops there quietly ([06](06-data-and-storage.md) §3.9). The new boot writes a new segment file, so the torn bytes are never appended to. | Correctness: decisions in the last ~5 ms before the crash are missing; rebuilt counters are slightly low (allowed by NFR-5). | `TornWriteTest` (truncate a segment at every byte offset of its last record; reader must stop cleanly every time) | FR-39, NFR-5 |
| FM-JRN-5 | Corruption in the middle of a file (bad sector, manual edit) | A bad record with good records after it | `prahari_journal_corrupt_records_total{kind="mid_file"}`, `prahari_journal_skipped_bytes_total`; ERROR log with file and offset | Skip to the next valid record and continue ([06](06-data-and-storage.md) §3.9). Recompute reports the resulting shard gaps. Recovery does not stop. | Correctness: counters for affected keys read low for up to 24 h; the determinism check marks those decisions "after a journal gap". | `MidFileCorruptionTest` (flip bytes in the middle; check skip and report) | FR-39, FR-41 |
| FM-JRN-6 | A segment file is deleted or unreadable (someone removed it by hand) | A whole hour of history is missing | Recompute: a burst of `prahari_recompute_shard_gaps_total`; file open errors in the log | Treat like FM-JRN-5: report and continue. Back-tests covering that hour get a `NO_JOURNAL_FILE` warning. An hour without any request has no file either, and the warning says so. | Same as FM-JRN-5, larger. | `BacktestTest` | FR-39, FR-42 |
| FM-JRN-7 | Two Prahari processes started on the same data directory | Both append; the journal becomes garbage | Second process fails to take the lock | On startup, take an exclusive lock on `data/.lock` (`FileChannel.tryLock()`). If it's taken, exit with a clear error. | None; prevented. | `DataDirLockTest` | FR-38 |

**Blast radius:** journal problems never slow down or block decisions (rule 2). At worst, while the journal queue is full, decisions become fast overload fallbacks. Corruption and lost files reduce **what can be replayed or recovered later**: the damage is to back-tests and to the next crash recovery, not to the current answer. Prahari never silently drops a record for an event that changed counters.

---

## 6. PostgreSQL

| ID | Failure | What happens | Detected by | Prahari does | Impact | Test | Reqs |
|---|---|---|---|---|---|---|---|
| FM-PG-1 | **Postgres down at startup** | Prahari can't load a rule set or profiles | Startup log; `prahari_postgres_up = 0` | Retry with backoff (1 s, 2 s, 4 s… up to 60 s total), then exit with a non-zero code. The admin port isn't open yet at this point, because the migrations come first. **Prahari does not start without a rule set:** it would have nothing to decide with. The decision port stays closed, so callers use their own fallback. | No decisions until Postgres is back. | `LifecycleTest` (nothing listens on the database port) | FR-22, FR-34 |
| FM-PG-2 | **Postgres down at runtime** | Admin actions fail | `prahari_postgres_up = 0`; admin API errors; health shows `DEGRADED` with `postgres: DOWN` ([05](05-api-spec.md) H1) | Decisions carry on untouched (rule 2): rules and profiles are already in memory. Admin calls (edit, publish, reload, new back-test) return `503 Service Unavailable` with a clear message. A running back-test keeps going and retries saving its results; after 5 minutes of failure it is marked failed in memory and saved when the DB returns. | Decisions: none. Analysts: can't change anything until it's back. | `LifecycleTest` (freeze the container; decisions go on) | FR-46, NFR-1 |
| FM-PG-3 | Postgres slow, or connection pool exhausted | Admin calls hang | Pool metrics (`hikaricp_connections_pending`), admin latency | Pool wait timeout 5 s, then `503`. Admin runs on its own threads, so it can't take resources from decisions. | Admin only. | `LifecycleTest` (a frozen Postgres is the slowest one) | FR-46 |
| FM-PG-4 | A Flyway migration fails at startup (bad SQL, schema edited by hand) | Schema is in an unknown state | Startup log | Refuse to start. Flyway runs each migration in a transaction, so Postgres rolls a failed one back. | No decisions until fixed. Deliberate: running on an unknown schema is worse. | Every server test starts with an empty database | NFR-14 |
| FM-PG-5 | Java on this computer uses an old time zone name, such as `Asia/Calcutta`, that Postgres doesn't know | Postgres refuses every connection | Startup log: `invalid value for parameter "TimeZone"` | Can't happen any more: the server and the simulator always run in UTC. | None. | `LifecycleTest` | FR-22 |

**Blast radius:** at runtime, only the admin side. Postgres is only on the decision path at **startup**, which is why FM-PG-1 is the one serious row here.

---

## 7. Rules

| ID | Failure | What happens | Detected by | Prahari does | Impact | Test | Reqs |
|---|---|---|---|---|---|---|---|
| FM-RUL-1 | **Publish with a compile error** | One rule among many is broken | API response: rule ID, line, column, message. `prahari_ruleset_publishes_total{result="compile_error"}` | Compile *every* active rule first. Any failure → reject the whole publish, write nothing, keep the current rule set (rule 3). | None. | `RuleSetApiTest` (a broken rule, too many rules) | FR-27, FR-33 |
| FM-RUL-2 | **Publish during heavy load** | Swap happens while thousands of requests are in flight | `prahari_ruleset_version` gauge changes; decision latency stays flat on the dashboard | One `AtomicReference.set()`. In-flight requests finish on the old rule set; new ones get the new one. Each shard changes its counter columns on its first message with the new version, which pauses that shard for a few milliseconds ([06](06-data-and-storage.md) §4.4). The response warns about counters that start cold. | No mixed decisions; a short latency bump if counters changed. New counters read zero at first (FM-RUL-6). | `RuleSetApiTest` (20 publishes under traffic; every decision's reasons must belong to its rule-set version). M12 measures p99 during publishes at 5,000 req/s | FR-5, FR-34, NFR-1 |
| FM-RUL-3 | Two analysts publish at the same moment | Two rule sets built from different snapshots of the rules | Second publish waits briefly | One lock in the process covers a publish from reading the rules until the swap ([06](06-data-and-storage.md) §2.5). Each gets its own version number in order. | None. | `RuleSetApiTest` | FR-33 |
| FM-RUL-4 | A rule compiles but is harmful (for example, it blocks most honest users) | The engine works perfectly, but the business suffers | `prahari_rule_matches_total{rule_id,mode}`; `BlockReviewRateSpike` alert: the `BLOCK` + `REVIEW` share is more than 2× its level over the previous 6 hours and above 2% ([11 Observability](11-observability.md) §6) | Nothing automatic, on purpose: Prahari can't know the analyst's intent. Defences are process: shadow first, back-test before live, one-call rollback (FR-35), and in V2, gradual rollout (FR-36). | Correctness: many false positives until rolled back. | `ShadowNeverAffectsDecisionTest`, `RuleSetApiTest` | FR-6, FR-35, FR-36, FR-42 |
| FM-RUL-5 | A rule throws while being evaluated | One rule can't give an answer | `prahari_rule_errors_total{rule_id}`; `RULE_ERROR` flag in the journal record | The language is designed so evaluation can't throw ([04 Rule language spec](04-rule-language-spec.md)). If it does anyway: treat that rule as "not matched" for this request, decide with the others, set the flag, alert. | Correctness: one rule misses this request. | `RuleErrorIsolationTest` (inject a throwing compiled rule) | FR-30, FR-40 |
| FM-RUL-6 | New counter starts cold after publish | A rule using it sees zeros for up to 24 h | Publish response warning; back-test labels | Warn. Recommend 24 h in `SHADOW`. A backfill fills the counter from the journal, and without one the rule can't go `LIVE` (FR-37). | Correctness: false negatives while cold. | `RuleSetApiTest`, `BackfillApiTest` | FR-19, FR-37 |

**Blast radius:** a bad publish is the single most dangerous *human* action. It can affect every request at its checkpoint within milliseconds. Shadow mode, back-testing and rollback exist to keep this blast radius small.

---

## 8. Profiles

| ID | Failure | What happens | Detected by | Prahari does | Impact | Test | Reqs |
|---|---|---|---|---|---|---|---|
| FM-PRF-1 | **Profile reload fails halfway** (DB connection drops at row 120,000 of 200,000) | Half a profile set is in memory | `prahari_profile_reloads_total{result="failed"}`; ERROR log; admin API returns an error; `profile_loads.status` stays `READY` with `error_message` set | The new set is built off to the side. On any error, throw it away. Old profiles stay active (rule 3). | None for decisions. | `ProfileReloadTest` (kill the DB connection halfway) | FR-22, FR-23 |
| FM-PRF-2 | Profile row count doesn't match `profile_loads` (the batch writer had a bug) | Data looks incomplete | Same metric; log shows expected vs loaded counts | Refuse to activate; old profiles stay. | None. | `ProfileReloadTest` | FR-23 |
| FM-PRF-3 | Not enough free heap to hold two profile sets during reload | Could run out of memory | Reload refused with a message; `jvm_memory_used_bytes` | Check free heap ≥ 2× the size of the new profiles before starting ([06](06-data-and-storage.md) §4.7). If it looks too small, collect garbage and look again, because garbage counts as used until then. Otherwise refuse. | None; the reload just doesn't happen. | `ProfileMemoryGuardTest` | FR-22, NFR-6 |
| FM-PRF-4 | Profile missing for a user (brand-new user) | Nothing to look up | `prahari_profile_misses_total{entity}` | Use the defined defaults; mark the facts as defaulted in the journal. | None; this is normal. | `MissingProfileDefaultsTest` | FR-25 |

**Blast radius:** profiles only change through an explicit reload, and a failed reload changes nothing. The worst realistic case is **stale** profiles (yesterday's), which is harmless for slow-changing facts.

---

## 9. Recovery

| ID | Failure | What happens | Detected by | Prahari does | Impact | Test | Reqs |
|---|---|---|---|---|---|---|---|
| FM-REC-1 | **Crash in the middle of recovery** | Process dies while replaying the journal | Startup logs; `prahari_recovery_in_progress` | Nothing special is needed. Recovery only **reads** the journal and builds memory. It writes nothing: the new boot's segment file is created only after recovery finishes. So the next start just runs recovery again from the beginning. | Only longer downtime. | `RecoveryTest` checks that recovery writes nothing; `SimulationTest` recovers again and again and compares the counters with a plain count | FR-44 |
| FM-REC-2 | Recovery too slow (more journal than expected) | Decision port stays closed longer than 60 s | `prahari_recovery_duration_seconds`, progress logs every 5 s (records read, % done) | Nothing automatic: opening early would mean deciding on half-built counters. With snapshots, recovery reads minutes of journal instead of a day. | Downtime longer than NFR-8. | `RecoveryBenchmark` (a 24-hour journal of 5 million decisions, NFR-8: about 15 s) | NFR-8, NFR-9 |
| FM-REC-3 | Gap in a shard's `shardSeq` during recompute | Events from the crash window (or a corrupted record) are missing | `prahari_recompute_shard_gaps_total`; WARN or ERROR log with shard and sequence range | Declare the gap, continue with the next event ([06](06-data-and-storage.md) §3.10). | Crash window: exactness after restart is unaffected. Corruption: affected keys read low. | `CounterReplayTest` (leave records out; check the gap is reported and later decisions are handled as documented) | FR-41, NFR-5 |
| FM-REC-4 | A journal record refers to a rule-set version Postgres doesn't have (DB restored from an older backup) | Recompute can't know which counters that version kept | ERROR log; `prahari_recompute_unknown_rule_set_total` | Use the nearest *older* known version's layout for those records, mark them inexact, continue. | Correctness: some counters may differ from live. Rare. | `CounterReplayTest` | FR-41 |
| FM-REC-5 | V2: snapshot corrupt, unreadable, or newer than what the crash left of the journal | Can't trust it | Checksums and footer; recovery looks for the snapshot's last event in the journal. `prahari_snapshot_load_failures_total` and the WARN log `snapshot_not_used` with the reason | Try the previous snapshot. If a shard has none left, full replay ([06](06-data-and-storage.md) §6.3). | Only slower recovery. Never wrong counters. | `RecoveryTest`, `SimulationTest` | FR-45 |
| FM-REC-6 | V2: taking a snapshot holds up a shard | Payments wait while the shard copies counters | `prahari_snapshot_pause_seconds` | A shard copies at most one page of 256 keys per step, plus the pages its current event changes ([06](06-data-and-storage.md) §6.1). | A slightly longer tail while a snapshot runs. | `run.sh snapshots` ([09](09-benchmark-plan.md), Experiment 9) | NFR-1, NFR-9 |

**Blast radius:** recovery affects availability (how long until Prahari answers again), not correctness, except where the journal itself is damaged.

---

## 10. Back-testing

| ID | Failure | What happens | Detected by | Prahari does | Impact | Test | Reqs |
|---|---|---|---|---|---|---|---|
| FM-BT-1 | **A back-test hogs CPU** | Live shards compete with replay for cores | `prahari_backtest_throttled_seconds_total`; decision p99 compared with and without a job running | One job at a time, on one low-priority thread, with its own private counter store (never the live shards). It also **throttles itself**: it works a quarter of the time (after 5 ms of work it rests three times as long), and it pauses for 50 ms after every 1,024 records while any live shard's queue is more than 25% full. | Back-tests take four times as long: about 50,000 records per second. Live decisions slow down only slightly. | `BacktestLoadTest` (live p99 with and without a 24 h back-test running) | FR-43 |
| FM-BT-2 | A back-test uses too much memory | Could push the heap over its limit | `jvm_memory_used_bytes`; the job's failure message | The private store keeps only counters that must be rebuilt. The job adds up what its counters and labels take while it runs, and stops when that is more than 300 MB. An estimate before the start would be a guess: nobody knows how many different users a range has. | The job fails with a clear message. | `BacktestTest` | FR-43, NFR-6 |
| FM-BT-3 | Range outside retention, or a segment deleted mid-job | Missing data | API validation; job warnings | Reject ranges that start before the retention time or end in the future ([05 API spec](05-api-spec.md) B1). If only the warm-up start is older than the oldest segment, run anyway with a `COUNTERS_NOT_WARM` warning. Segments being read are protected from the retention sweeper ([06](06-data-and-storage.md) §3.8). A manually deleted file → warning in the results (FM-JRN-6). A file deleted while it is read → the job fails. | None, or a warning. | `BacktestApiTest`, `BacktestTest` | FR-42 |
| FM-BT-4 | Prahari restarts while a job is `RUNNING` | Job never finishes | Job stuck in `RUNNING` | On startup, mark every `RUNNING` job `FAILED` with "interrupted by restart". The analyst can re-run it; jobs only read data, so re-running is safe. | Lost work only. | `BacktestApiTest` | FR-42 |
| FM-BT-5 | Label file missing, or from a different simulator run | Can't report frauds caught | `404` at job creation if the named file isn't in the labels folder ([05 API spec](05-api-spec.md) B1); job warning: "N% of requests unlabelled" | Still report match counts. Labels are only joined into the report; they never enter the engine or the journal. Give fraud numbers only if at least one request of the range has a label. | Less detail in the report. | `BacktestApiTest`, `BacktestTest` | FR-42, FR-49 |

**Blast radius:** back-tests share only the CPU and heap with live traffic. They never touch live shards, live rules or live profiles.

---

## 11. JVM and garbage collection

| ID | Failure | What happens | Detected by | Prahari does | Impact | Test | Reqs |
|---|---|---|---|---|---|---|---|
| FM-JVM-1 | **A long GC pause** (every thread frozen for tens of milliseconds) | Requests exceed their deadline while frozen; when threads resume, the answer is already late | `jvm_gc_pause_seconds`; JFR recording; latency spikes with matching GC events | Prevention: generational ZGC (pauses well under 1 ms), allocation-free shard path (NFR-7), pre-sized arrays. Deadlines use `System.nanoTime()`, so after a pause the handler sees the time has passed and gives the fallback immediately instead of waiting more. | Latency: responses during a long pause break NFR-3. The benchmark's coordinated-omission correction makes this visible instead of hiding it. | [Benchmark Experiment 4](09-benchmark-plan.md#experiment-4-g1-vs-generational-zgc): with G1 the harness sees pauses of 20 to 31 ms, with ZGC 0.035 ms | NFR-3, NFR-7 |
| FM-JVM-2 | **Out of memory from too many keys** (for example, an attacker sends millions of random device IDs) | Key count grows until the heap runs out | `prahari_shard_keys{shard}`; alert at 80% of the per-shard cap | Each shard has a **hard key cap** (`prahari.shard.max-keys`, sized from the memory budget). At the cap, new keys are not stored: their counters read as 0, the record gets the `COUNTER_UNTRACKED` flag, and a metric counts it. **Not built yet**, only the key count is visible. Existing keys keep working. | Correctness: new keys are invisible to counter rules (a fraudster with fresh IDs looks quiet), though profile facts like "new device" still fire. Exact replay is not claimed for flagged records ([06](06-data-and-storage.md) §4.6). Much better than crashing. | `KeyCapTest` (flood with random keys; heap stays bounded; flag set) | FR-20, NFR-6 |
| FM-JVM-3 | Any other `OutOfMemoryError` | JVM state is unreliable | JVM log; heap dump file | Run with `-XX:+ExitOnOutOfMemoryError -XX:+HeapDumpOnOutOfMemoryError`. `bootRun` sets both. The process exits and has to be started again; recovery rebuilds (rule 5). | Downtime ~recovery time. | None yet | FR-44 |
| FM-JVM-4 | CPU starvation (the load generator on the same laptop, thermal throttling) | Everything slows; benchmarks lie | OS CPU metrics; benchmark records the setup | Nothing at runtime. The benchmark plan requires recording hardware and setup ([09 Benchmark plan](09-benchmark-plan.md)). | Latency numbers are unreliable. | Benchmark checklist | NFR-12 |

**Blast radius:** the JVM is shared by everything. A GC pause or OOM hits **every** request at once. That's why the hot path avoids creating objects, and why OOM means restart.

---

## 12. Clock

The design takes each event's timestamp from an **injectable clock** at receive time, and counters use only that timestamp ([03 Design doc](03-design-doc.md) §3 and §7). This section decides how that clock behaves when the computer's wall clock misbehaves.

**Prahari's receive clock never goes backwards.** It works like this:

1. **At startup**, the clock's starting point ("anchor") is the larger of: the wall clock now, and the newest receive time in the journal + 1 µs. So time never goes backwards across a restart.
2. **After that**, time = anchor + elapsed time measured by `System.nanoTime()`. `nanoTime` is a monotonic timer: it only counts forward and ignores wall-clock changes.
3. **Every 10 seconds**, Prahari compares its clock with the wall clock and publishes the difference as `prahari_clock_skew_seconds` (above zero: Prahari's clock is ahead). If the wall clock is *ahead*, Prahari moves its anchor forward by at most 100 ms per check (it "slews" gently instead of jumping). It never moves backwards.
4. Every stamp is also at least the previous stamp, so two threads can never produce a time that goes backwards.

| ID | Failure | What happens | Detected by | Prahari does | Impact | Test | Reqs |
|---|---|---|---|---|---|---|---|
| FM-CLK-1 | **Wall clock jumps backwards** (NTP correction, someone changes the time) | With a naive clock: buckets go back in time, counters mix old and new data, replay breaks | `prahari_clock_skew_seconds` goes up; alert if it is above 1 s | Ignore it. The receive clock keeps counting forward from `nanoTime`. | None for counters. Receive times drift from the wall clock until the wall clock catches up; visible in the skew metric. | `ClockBackwardsTest` (fake wall clock jumps back 1 h; receive times stay increasing; counters match reference) | FR-16, NFR-4 |
| FM-CLK-2 | Wall clock jumps forward (wrong time set, or a large NTP correction) | Following it instantly would make 1-minute and 1-hour counters forget everything at once: a fraud burst could slip through | `prahari_clock_skew_seconds` goes below zero; alert if it is below −1 s | Catch up gently: at most 100 ms per 10 s. Windows age slightly faster than real time while catching up. | Correctness: slight early expiry while slewing. Much safer than an instant jump. | `ClockForwardTest` | FR-16 |
| FM-CLK-3 | After a restart, the wall clock is *behind* the journal's newest time | New events would be stamped before old ones | Startup log: "clock anchored to journal time" | The anchor rule (step 1) handles it. | None. | `RestartClockAnchorTest` | NFR-4, FR-44 |
| FM-CLK-4 | Deadline measured with the wall clock | A clock jump could make deadlines fire early or never | Code review | Deadlines always use `System.nanoTime()`, never the receive clock or wall clock. | None. | `DeadlineUsesMonotonicTimeTest` | FR-7, NFR-3 |

**Blast radius:** without these rules, one clock jump would corrupt every counter at once. With them, the worst case is receive times that differ from the wall clock by a known, published amount.

---

## 13. Kafka outcome feed

| ID | Failure | What happens | Detected by | Prahari does | Impact | Test | Reqs |
|---|---|---|---|---|---|---|---|
| FM-KFK-1 | **Kafka down, or the feed is behind** | Counters of outcomes and the blocklist hear nothing new | `prahari_outcome_consumer_lag_records`, `prahari_outcome_event_age_seconds`; WARN `outcome_feed_waits` after some 10 s without an answer from Kafka | Decisions continue, also if Kafka is away when Prahari starts. The feed tries again every second and goes on where it was. | Correctness: rules on outcomes are weaker while it lasts. Latency: none. | `OutcomeFeedTest` (Kafka stands still, then answers again; start without Kafka) | FR-52, FR-53 |
| FM-KFK-2 | **Poison message** (can't be parsed, unknown outcome, missing ID, time in the future) | A naive consumer retries forever and the whole partition stops | `prahari_outcomes_dlq_total`; ERROR `outcome_unusable` with partition, offset and reason, never the message | Copies the message as it is to `payment-outcomes.dlq`, then moves on. Only if even that fails does the feed wait. | One outcome lost (kept in the dead-letter topic for inspection). | `OutcomeFeedTest` | FR-52 |
| FM-KFK-3 | Duplicate delivery after a crash (Kafka delivers "at least once") | The same outcome could be counted twice | Nothing to detect: it can't happen | Every `OUTCOME` journal record carries its partition and offset. On restart, the feed goes on behind the highest one in the journal and the snapshots ([06](06-data-and-storage.md) §3.7, [08 Test plan](08-test-plan.md) D-10). Kafka's offsets are committed only after the record is on disk. | None. | `OutcomeCrashTest` (servers killed in the middle of the feed, then every counter compared), `SimulationTest` (thousands of crashes), `ThreadedRun` | FR-52, FR-41 |
| FM-KFK-4 | Very late outcome (a chargeback days later, older than the window) | No bucket to put it in | `prahari_outcomes_too_old_total` | Counts nothing, but writes the journal record. `FRAUD_CONFIRMED` still updates the blocklist, which has no window. | None beyond the documented limit. | `CounterTablePropertiesTest` (random lateness up to 30 hours, compared with a simple reference), `OutcomeFeedTest` | FR-54, FR-55 |
| FM-KFK-5 | The topic is deleted and created again, but the journal is kept | The places in the journal belong to the old topic | Lag that doesn't fit, or a jump of `prahari_outcome_events_total` | Nothing: Prahari can't tell the topics apart. Use a new topic only with a new data folder. | Outcomes may be skipped or counted twice. | none: documented limit | FR-52 |

**Blast radius:** outcomes only feed counters and blocklists that some rules read. A broken feed weakens those rules. It never stops or slows decisions.

---

## 14. V2: LLM rule assistant

| ID | Failure | What happens | Detected by | Prahari does | Impact | Test | Reqs |
|---|---|---|---|---|---|---|---|
| FM-LLM-1 | **LLM returns garbage** (prose, wrong syntax, made-up features) | Not a valid rule | `prahari_assist_requests_total{result="compile_failed"}`; logged in `rule_assist_requests` | Compile it. On failure, retry once with the compiler error in the prompt. Still failing → return the error to the analyst. Nothing saved as a rule. | None. | Eval set: compile-pass rate ([03 Design doc](03-design-doc.md) §14.5) | FR-58, FR-59, FR-60 |
| FM-LLM-2 | LLM returns a rule that compiles but is harmful (matches nearly everything) | A dangerous draft | Automatic back-test shows a high match rate | Saved as `DRAFT` only. Back-test starts automatically; the analyst sees results and a warning if it matches more than 5% of requests. **It can never go straight to `LIVE`.** | None until a human promotes it. | `AssistNeverLiveTest` (API) | FR-59 |
| FM-LLM-3 | LLM provider slow, down or rate-limited | Analyst waits | `prahari_assist_requests_total{result="provider_error"}`, `prahari_assist_latency_seconds` | 30 s timeout, clear error. Runs on admin threads only. | None for decisions. | `AssistTimeoutTest` (fake client) | FR-58 |
| FM-LLM-4 | The plain-English description contains instructions trying to trick the LLM ("prompt injection") | The LLM could output something unexpected | Same as FM-LLM-1/2 | The only output that matters is rule text, and that must compile in a language that can't run code (FR-30), then go through draft → back-test → shadow. More in [12 Security and privacy](12-security-and-privacy.md). | Small. | Security test cases in the eval set | FR-30, FR-59 |

**Blast radius:** the assistant only ever creates drafts. The worst outcome is a wasted analyst minute or a bad draft that a human rejects.

---

## 15. The worst risks, ranked

Severity: **High** = wrong decisions for many requests, or lost data. **Medium** = degraded (more fallbacks, slower, weaker rules). **Low** = admin or reporting only.

| Rank | ID | Failure | Severity | Likelihood (in this project) | Main defence |
|---|---|---|---|---|---|
| 1 | FM-RUL-4 | Harmful rule goes live | High | Medium | Shadow, back-test, rollback, V2 rollout |
| 2 | FM-SHD-6 | Queue bug loses messages | High | Medium (hand-written concurrent code) | Stress tests, determinism test, JCTools switch |
| 3 | FM-SHD-1 | Shard thread dies | High | Low | Crash and recover |
| 4 | FM-JVM-2 | Key explosion → OOM | High | Low (needs an attack or bug) | Key cap |
| 5 | FM-CLK-1 | Clock jumps backwards | High without the fix | Medium on laptops (sleep/wake, NTP) | Monotonic receive clock |
| 6 | FM-JRN-1 | Disk full | Medium | Medium (journal is large, see [06](06-data-and-storage.md) §3.6) | Emergency retention; overload fallback instead of dropping records |
| 7 | FM-JVM-1 | Long GC pause | Medium | Low with ZGC | Allocation-free path |
| 8 | FM-REQ-3 | Overload | Medium | Medium in benchmarks | Load shedding |
| 9 | FM-REC-2 | Slow recovery | Medium | Low since snapshots | Snapshots every 5 minutes |
| 10 | FM-PG-1 | Postgres down at startup | Medium | Low | Retry, then refuse to start |

---

## 16. What we deliberately don't handle

Saying this out loud is part of the design. Each item is a conscious choice, not an oversight.

| Not handled | Why not | What a real system would do |
|---|---|---|
| **The machine or its disk dies** | Prahari is one process on one machine ([01 PRD](01-product-requirements.md) §6). | Replicas on other machines ([14 Multi-node design](14-multi-node-design.md)). |
| **The ~5 ms of decisions lost in a crash** | Accepted tradeoff for speed ([ADR-005](adr/ADR-005-journal-group-commit.md), NFR-5). Risk counters are approximate by nature. | fsync before reply, or replicate before reply, at a latency cost. |
| **A disk that lies about fsync** (says "done" while data sits in a volatile cache) | Can't be fixed in software. | Server-grade disks with power-loss protection. |
| **Starting without Postgres using a cached rule set** | Simpler to refuse. Postgres runs in the same Docker Compose. | Keep the last published rule set in a local file as a backup. |
| **64-bit key hash collisions** | Chance is negligible at this scale; accepted in the design doc (§7). | Store full keys, or 128-bit hashes. |
| **Repairing one dead shard while others keep running** | Possible (replay only that shard's stream), but complex. Restarting is simpler and well tested. | Per-shard rebuild from snapshot + journal. |
| **Malicious admin with a valid API key** | Out of scope for a single-user portfolio project. | Roles, approvals for publish (two-person rule), audit log. See [12](12-security-and-privacy.md). |
| **Encrypting the journal or Postgres** | Data is simulated. | Encryption at rest, key management. |
| **Exact counters while at the key cap or after a mid-file corruption** | Flagged and reported instead. | More memory; replicated logs. |
| **Running across time zones, leap seconds** | Everything is UTC epoch microseconds; leap seconds are smoothed by the OS clock and absorbed by the monotonic clock. | Same. |

---

## Decisions made in this document

1. **A dead shard thread makes the process exit** (after flushing the journal) so Docker restarts it and recovery rebuilds everything. Meanwhile requests touching that shard get `FALLBACK_OVERLOAD` immediately. Records still waiting on the dead shard are flushed with `shardSeq = -1` for it; this is the only use of `-1`. See FM-SHD-1.
2. **A hanging shard is reported after 0.5 s** by the heartbeat (FM-SHD-2). A person restarts Prahari. Treating a shard that hangs for more than 10 s as dead is designed, but not built.
3. **Shard updates compute all positions before writing**, so a per-message exception can't leave a half-applied update (FM-SHD-5).
4. **Journal problems never block decisions, and Prahari never silently drops a journal record for an event that changed counters.** Each request reserves a journal-queue slot before contacting shards; with no free slot it gets `FALLBACK_OVERLOAD` and touches nothing. A slow or full disk fills the queue, so requests get the overload fallback until it drains (FM-JRN-1, FM-JRN-3; [03 Design doc](03-design-doc.md) §11).
5. **A lock file (`data/.lock`) prevents two processes sharing a data directory** (FM-JRN-7).
6. **Prahari refuses to start without Postgres** after 60 s of retries; at runtime, Postgres loss affects only the admin API (FM-PG-1, FM-PG-2).
7. **Publishes are serialised with a lock in the process**, not in Postgres: a database lock ends with the commit, before the swap (FM-RUL-3).
8. **A rule that throws counts as "not matched"** for that request; the decision continues, flagged with `RULE_ERROR` (FM-RUL-5).
9. **No automatic action on a harmful-but-valid rule**; only the `BlockReviewRateSpike` alert defined in [11 Observability](11-observability.md) §6 (FM-RUL-4).
10. **Unknown rule-set versions during recompute use the nearest older layout** and are marked inexact (FM-REC-4).
11. **Back-tests throttle themselves**: they work a quarter of the time, pause when a shard queue passes 25%, and stop when their counters and labels take more than 300 MB (FM-BT-1, FM-BT-2).
12. **Jobs left `RUNNING` by a restart are marked `FAILED`** on startup (FM-BT-4).
13. **Each shard has a hard key cap.** New keys beyond it read as 0 and are flagged `COUNTER_UNTRACKED` instead of risking OOM (FM-JVM-2).
14. **The JVM exits on any `OutOfMemoryError`** and writes a heap dump (FM-JVM-3).
15. **The receive clock is monotonic**: anchored at startup to max(wall clock, newest journal time + 1 µs), advanced by `System.nanoTime()`, slewed forward at most 100 ms per 10 s, never moved backwards. Deadlines always use `nanoTime` (§12).
16. **Poison messages go to a dead-letter topic** `payment-outcomes.dlq` (FM-KFK-2).
17. **V2 LLM drafts that match more than 5% of requests in their back-test show a warning**; the assistant call times out after 30 s (FM-LLM-2, FM-LLM-3).
18. **Metric and test names in this document are proposals**, owned by [11 Observability](11-observability.md) and [08 Test plan](08-test-plan.md).
