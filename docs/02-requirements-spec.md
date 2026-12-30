# 02 · Requirements spec

> **What is this document?**
> A numbered list of exactly what Prahari must do (**functional requirements, FR**) and how well it must do it (**non-functional requirements, NFR**). Each requirement has an ID so tests, milestones and code reviews can point to it ("this test covers FR-21").
> Often called an **SRS** (Software Requirements Specification). On many teams this is a section of the design doc. We keep it separate because it's long.

**How to read a requirement:** "must" means required. "V1" or "V2" says which version builds it, "Later" that it may come after V2, and "Not planned" that it is only designed ([plan](13-implementation-plan.md) §2). "Check" says how we'll know it's done.

---

## Functional requirements

### A. Decisions

| ID | Requirement | Version | Check |
|---|---|---|---|
| FR-1 | Prahari must accept a decision request for a checkpoint (`PAYMENT` or `ADD_PAYEE`) and return one of `ALLOW`, `CHALLENGE`, `REVIEW`, `BLOCK`. | V1 | API test |
| FR-2 | Every decision must include reason codes: the IDs of the live rules that matched. If none matched, the reason list is empty and the decision is `ALLOW`. | V1 | API test |
| FR-3 | If several live rules match, the strictest action wins: `BLOCK` > `REVIEW` > `CHALLENGE` > `ALLOW`. | V1 | Unit test |
| FR-4 | Every decision must include the rule-set version used, and a decision ID. | V1 | API test |
| FR-5 | A decision must be made using exactly one rule set, even if a new rule set is published mid-request. | V1 | Concurrency test |
| FR-6 | Shadow rules must be evaluated on every request at their checkpoint. Their results are recorded and counted in metrics, but never change the decision. | V1 | Unit + API test |

### B. Time limit and overload

| ID | Requirement | Version | Check |
|---|---|---|---|
| FR-7 | Every request has a time limit (default 20 ms server-side). If gathering facts isn't finished in time, Prahari must return the fallback decision. | V1 | Fault-injection test |
| FR-8 | Fallback decision: `ALLOW` if amount ≤ the fallback threshold (default ₹2,000), otherwise `REVIEW`. Reason code `FALLBACK_TIMEOUT`. For `ADD_PAYEE`, fallback is `ALLOW`. | V1 | Unit test |
| FR-9 | If the journal queue or a shard's queue is full, Prahari must immediately return the fallback with reason `FALLBACK_OVERLOAD` (load shedding). It must never wait indefinitely. | V1 | Load test |
| FR-10 | The fallback threshold and time limit are part of the rule-set configuration, so they change with a rule-set publish. | V1 | API test |

### C. Idempotency

| ID | Requirement | Version | Check |
|---|---|---|---|
| FR-11 | Each request carries a `requestId` from the caller. A repeat of the same `requestId` within 10 minutes must return the same decision and must not change any counter. | V1 | Concurrency test |
| FR-12 | Two concurrent requests with the same `requestId` must produce one evaluation; both callers receive the same decision. | V1 | Concurrency test |
| FR-13 | After a restart, idempotency must still hold for requests from the last 10 minutes (rebuilt from the journal). | V1 | Recovery test |

### D. Counters

| ID | Requirement | Version | Check |
|---|---|---|---|
| FR-14 | Prahari must keep counters keyed by entity: `user`, `device`, `payee`, and the pair `user→payee`. | V1 | Unit test |
| FR-15 | Counter types: **count** (number of events), **sum** (total amount), **distinct** (number of different payers, for payees). | V1 | Unit test |
| FR-16 | Windows: last 1 minute, 1 hour, 24 hours. Precision is 1/12 of the window (5 s, 5 min, 2 h), using 12 buckets per window (see design doc §7). | V1 | Property test against a reference implementation |
| FR-17 | Counter values seen by a decision describe history **before** that request. The request itself is then added. | V1 | Unit test |
| FR-18 | Counters count **attempts** (every request at a checkpoint), including blocked ones. | V1 | Unit test |
| FR-19 | Prahari must only maintain counters that some active rule (live or shadow) uses. | V1 | Unit test |
| FR-20 | Keys with no activity in the last 26 hours (24-hour window plus one 2-hour bucket of grace, measured in event time) must be removed, so memory doesn't grow forever. | V1 | Memory test |
| FR-21 | A distinct counter must cap how many different values it tracks per key (default 10,000). Once capped, it reports "saturated". | V1 | Unit test |

### E. Profiles

| ID | Requirement | Version | Check |
|---|---|---|---|
| FR-22 | Prahari must load profiles (slow-changing facts per user and payee) from Postgres into memory at startup, and on an admin "reload" command. | V1 | Integration test |
| FR-23 | A profile reload must swap atomically: a decision sees either the old profiles or the new ones, never a mix. | V1 | Concurrency test |
| FR-24 | Each profile load has a version number, recorded with every decision. | V1 | API test |
| FR-25 | Missing profiles (brand-new user) must produce defined default values, not errors. | V1 | Unit test |

### F. Rules and the rule language

| ID | Requirement | Version | Check |
|---|---|---|---|
| FR-26 | Rules are written in the Prahari rule language ([spec](04-rule-language-spec.md)). Each rule has an ID, checkpoint, condition, action, mode and description. | V1 | Compiler tests |
| FR-27 | The compiler must reject invalid rules with a clear message, including line and column. | V1 | Compiler tests |
| FR-28 | The compiler must reject type errors (for example comparing an amount to true/false). | V1 | Compiler tests |
| FR-29 | The compiler must list the counters and profile fields each rule needs, so Prahari maintains exactly those counters. | V1 | Unit test |
| FR-30 | Rule evaluation must have no side effects and cannot run arbitrary code. | V1 | Security test |

### G. Rule lifecycle

| ID | Requirement | Version | Check |
|---|---|---|---|
| FR-31 | Rule modes: `DRAFT`, `SHADOW`, `LIVE`, `DISABLED`. Only `SHADOW` and `LIVE` rules run. | V1 | API test |
| FR-32 | Editing a rule creates a new version of it. Old versions are kept. | V1 | API test |
| FR-33 | Publishing compiles all active rules into a new rule set. If any rule fails to compile, nothing changes. | V1 | API test |
| FR-34 | A published rule set takes effect for new requests immediately, without a restart. | V1 | Integration test |
| FR-35 | It must be possible to roll back to any earlier rule-set version. | V1 | API test |
| FR-36 | A live rule can be limited to a percentage of users (stable per user) and/or a segment (for example one merchant category). | Not planned | Unit test |
| FR-37 | Before a rule that uses a new counter goes live, Prahari can fill that counter from journal history (backfill). | Not planned | Integration test |

### H. Journal, replay and back-testing

| ID | Requirement | Version | Check |
|---|---|---|---|
| FR-38 | Every decision must be written to the journal, except overload fallbacks caused by a full journal queue, which touch no counters and are only counted in a metric. Each record holds: the request, the facts used, shard sequence numbers, rule-set version, profile version, decision, reasons, shadow results and timing. | V1 | Integration test |
| FR-39 | Journal records must carry a checksum. A corrupted or half-written record must be detected and skipped at the end of the file. | V1 | Fault-injection test |
| FR-40 | **Facts replay:** re-evaluating recorded facts with the recorded rule set must reproduce every recorded decision. | V1 | Determinism test |
| FR-41 | **Recompute:** rebuilding counters from the journal must reproduce the exact counter values each live decision saw. | V1 | Determinism test |
| FR-42 | **Back-test:** given a time range and candidate rules, Prahari must report, per rule, how many requests it would have matched. If simulator labels are available, it also reports frauds caught and honest requests affected. | V1 | Integration test |
| FR-43 | Back-tests run as background jobs and must not slow down live decisions noticeably. | V1 | Benchmark |

### I. Recovery

| ID | Requirement | Version | Check |
|---|---|---|---|
| FR-44 | On startup, Prahari must rebuild counters by replaying the last 24 hours of journal before accepting requests. | V1 | Recovery test |
| FR-45 | **V2:** Prahari must take periodic snapshots of counters and recover from the latest snapshot plus the journal after it. | V2 | Recovery test |

### J. Admin API

| ID | Requirement | Version | Check |
|---|---|---|---|
| FR-46 | REST endpoints for: rules (create, edit, change mode, list, history), validate, publish, rule-set versions and rollback, back-test jobs, profile reload, health. | V1 | API tests |
| FR-47 | The admin API must require an API key. | V1 | Security test |

### K. Simulator

| ID | Requirement | Version | Check |
|---|---|---|---|
| FR-48 | The simulator must generate honest traffic and the four fraud scenarios (account takeover, mule, card testing, payee-add spree) at a configurable rate. | V1 | Manual + tests |
| FR-49 | The simulator must write ground-truth labels to a separate file keyed by `requestId`. Labels are never sent to Prahari. | V1 | Test |
| FR-50 | The simulator must generate matching profile data (history) for its users and payees. | V1 | Test |
| FR-51 | Runs must be reproducible from a seed: same seed, same traffic. | V1 | Test |

### L. Outcome feed and late events (V2)

| ID | Requirement | Version | Check |
|---|---|---|---|
| FR-52 | **V2:** Prahari must consume payment outcomes (`SUCCESS`, `FAILED`, `CHARGEBACK`, `FRAUD_CONFIRMED`) from a Kafka topic. | V2 | Integration test |
| FR-53 | **V2:** outcome counters (for example successful amount in 24 h) are available to rules. | V2 | Unit test |
| FR-54 | **V2:** `FRAUD_CONFIRMED` outcomes add the device and payee to blocklists that rules can check. | V2 | Integration test |
| FR-55 | **V2:** late events go into the correct time bucket if still inside the window; older events are dropped and counted in a metric. | V2 | Property test |

### M. Hot keys (V2)

| ID | Requirement | Version | Check |
|---|---|---|---|
| FR-56 | **V2:** Prahari must detect keys receiving a disproportionate share of traffic and report them in metrics. | V2 | Load test |
| FR-57 | **V2:** count and sum counters for hot keys can be split across sub-keys so one shard isn't overloaded. | V2 | Load test |

### N. LLM rule assistant (later)

| ID | Requirement | Version | Check |
|---|---|---|---|
| FR-58 | Given a plain-English description, the assistant must produce a rule in the rule language as a `DRAFT`. | Later | Eval set |
| FR-59 | Every generated rule must pass the compiler, and its back-test result must be shown, before it can move to `SHADOW`. It can never go straight to `LIVE`. | Later | API test |
| FR-60 | An evaluation set of at least 50 prompts with expected rules; report the compile-pass rate and match rate. | Later | Eval report |

---

## Non-functional requirements

| ID | Requirement | Version | Check |
|---|---|---|---|
| NFR-1 | **Latency:** end-to-end (gRPC) p99 ≤ 5 ms at 5,000 requests/second on the reference laptop. First target; may be revised after first measurement, with the reason recorded. | V1 | [Benchmark plan](09-benchmark-plan.md) |
| NFR-2 | **Latency:** engine-only (no network) p99 ≤ 500 µs at the same rate. First target. | V1 | Benchmark |
| NFR-3 | **Deadline:** at most 1 in 10,000 responses is sent later than the time limit plus 1 ms. *Changed in M12, before: no response at all.* An ordinary operating system does not promise when it wakes a waiting thread ([09 §7.3](09-benchmark-plan.md)). | V1 | Benchmark |
| NFR-4 | **Determinism:** facts replay and recompute must match live results 100% (FR-40, FR-41). | V1 | Determinism test |
| NFR-5 | **Durability:** after a process crash, at most the decisions from the last group-commit interval (default 5 ms) may be missing from the journal. | V1 | Crash test |
| NFR-6 | **Memory:** with 200,000 active users, heap use must stay under 2 GB. | V1 | Memory test |
| NFR-7 | **Hot path allocation:** the shard's counter update and read path must allocate no objects (JFR check). | V1 | JFR test |
| NFR-8 | **Startup:** recovery from a 24-hour journal containing 5 million decisions must finish in under 60 s. First target. (Sustained 1,000 req/s for a full day would be ~86M records. That's a benchmark load, not the recovery reference.) | V1 | Recovery test |
| NFR-9 | **Recovery (V2):** snapshot-based recovery must be at least 5x faster than full replay. First target. | V2 | Recovery test |
| NFR-10 | **Observability:** latency histograms, decision counts by action, shadow matches, fallbacks, queue depths and journal lag must be exposed to Prometheus. | V1 | Manual check |
| NFR-11 | **Security:** no secrets in the repository; admin API protected by an API key; rule language can't execute arbitrary code. | V1 | Review |
| NFR-12 | **Reproducibility:** every benchmark has a script and records hardware, JDK version and flags. | V1 | Review |
| NFR-13 | **Code quality:** `prahari-core` depends on no web framework. Unit-test coverage of `prahari-core` ≥ 80% of lines. | V1 | Build report |
| NFR-14 | **Portability:** runs on Windows, macOS and Linux with Java 25 and Docker (for Postgres, Prometheus, Grafana, and Kafka in V2). | V1 | Manual check |
