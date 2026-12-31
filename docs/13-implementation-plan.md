# 13 · Implementation plan and milestones

> **What is this document?**
> The order in which Prahari gets built, broken into milestones. Each milestone has a goal, a task checklist, "done when" checks tied to requirement IDs, a demo, a size, and the interview story it gives you.
> Often called an **implementation plan**, **project plan**, **milestone plan** or **roadmap**. Design docs often end with a "milestones" section; some teams track the same thing as a list of deliverables. The idea is the same everywhere: split a big project into small steps that each produce something working and checkable.

| | |
|---|---|
| **Status** | Draft v1 |
| **Owner** | Aira Jena |
| **Last updated** | 2026-12-24 |
| **Related** | [02 Requirements spec](02-requirements-spec.md), [03 Design doc](03-design-doc.md), [08 Test plan](08-test-plan.md), [09 Benchmark plan](09-benchmark-plan.md), [11 Observability](11-observability.md), [12 Security](12-security-and-privacy.md) |

---

## 1. How to use this plan

### 1.1 The rules

1. **One milestone at a time.** Finish it, demo it, tick its "done when" list, then start the next. Half-finished milestones pile up into a project that never works end to end.
2. **Every milestone ends with something that works on its own.** A library with passing tests counts. "I wrote half the classes" doesn't.
3. **"Done when" means tested.** Each check names the requirement (FR-…/NFR-…) it proves and the test that proves it. If you can't point to a test or a measurement, it isn't done.
4. **V2 starts only after V1 is complete and measured** (M12). This is the main defence against scope creep ([PRD risks](01-product-requirements.md#9-risks)).
5. **No calendar dates.** Sizes (S/M/L) describe effort relative to each other. Track how long each one really took; that's useful data for your next estimate.

### 1.2 Sizes

| Size | Meaning |
|---|---|
| **S** | One clear piece of work. Few new concepts. |
| **M** | Several pieces. Some new concepts to learn. |
| **L** | The hardest milestones. Many tests, tricky concurrency or correctness. Expect to rewrite part of it once. |

### 1.3 The workflow for each milestone

This is how professional engineering teams work day to day, scaled down to one person.

1. **Re-read** the design-doc sections and specs the milestone touches (listed under each milestone).
2. **Create a branch** named after the milestone, for example `m03-rule-language`.
3. **Work in small commits.** Each commit does one thing and leaves the build green. Use short messages such as `feat(counters): add 12-bucket window ring`. Small commits make bugs easy to find later (`git bisect`) and make your history readable to interviewers who look at your GitHub.
4. **Write tests alongside code**, not at the end. For the core parts, write the test first.
5. **Open a pull request into `main`**, even though you're the only developer. Fill in a short description: which FR/NFR IDs it covers, which tests prove them, what changed in the docs. Review your own diff the next day before merging. CI must be green.
6. **Update the docs when the design changes.** If the code ends up different from the design doc, fix the doc in the same PR. If you change a real decision, **write a new ADR** instead of silently editing the old one ([00 Start here](00-start-here.md#how-to-use-these-docs-while-building)).
7. **Record surprising numbers** in the results section of the [benchmark plan](09-benchmark-plan.md).
8. **Demo it** (to yourself, a friend, or a short screen recording), tick the checklist, merge, and tag the commit (`m03-done`).

### 1.4 The "done" checklist every milestone shares

On top of each milestone's own list:

- [ ] All its "done when" checks pass, in CI, not just on your machine.
- [ ] `prahari-core` line coverage still ≥ 80% (NFR-13).
- [ ] No new secrets in the repo; the secret scan passes (NFR-11).
- [ ] Docs and ADRs match the code.
- [ ] You can explain every line in the hand-written areas (§7) without looking at notes.
- [ ] The progress tracker (§2) is updated.

---

## 2. Milestones at a glance (progress tracker)

| # | Milestone | Version | Size | Status |
|---|---|---|---|---|
| M0 | Repo skeleton | V1 | S | ☑ |
| M1 | Counters | V1 | M | ☑ |
| M2 | Shards and queues | V1 | L | ☑ |
| M3 | Rule language | V1 | L | ☑ |
| M4 | Decision pipeline (in-process) | V1 | L | ☑ |
| M5 | Journal | V1 | M | ☑ |
| M6 | Replay, recompute and crash recovery | V1 | L | ☑ |
| M7 | Simulator, labels and profiles | V1 | M | ☑ |
| M8 | Postgres and admin API | V1 | L | ☑ |
| M9 | gRPC decision server and end-to-end | V1 | M | ☑ |
| M10 | Back-testing and detection report | V1 | M | ☑ |
| M11 | Observability | V1 | M | ☑ |
| M12 | Benchmarks, results and README | V1 | L | ☑ |
| — | **V1 complete** (tag `v1.0`) | | | ☑ |
| M13 | Gradual rollout and segments | V2 | S | ☑ |
| M14 | Snapshots and fast recovery | V2 | M | ☑ |
| M15 | Hot keys | V2 | M | ☑ |
| M16 | Kafka outcome feed, blocklists, late events | V2 | L | ☑ |
| M17 | Backfill | V2 | M | ☑ |
| M18 | LLM rule assistant and eval set | later | M | later |
| M19 | Polished dashboards and alerts | V2 | S | ☑ |
| M20 | Final write-up | V2 | M | ☑ |
| — | **V2 complete** (tag `v2.0`) | | | ☑ |

**Scope of Version 2** (decided 2026-12-30): everything except M18, the LLM rule assistant. It may come later as a project step of its own, and its section stays in this plan as a design. M14, M15 and M16 were built first, because they are the hard problems, then M13, M17 and M19.

---

## 3. Dependency diagram

An arrow `A --> B` means "B needs A to be finished first". Build in number order; the diagram shows *why* that order works and which parts are independent.

```mermaid
flowchart TD
    M0[M0 Repo skeleton] --> M1[M1 Counters]
    M0 --> M3[M3 Rule language]
    M1 --> M2[M2 Shards + queues]
    M2 --> M4[M4 Decision pipeline]
    M3 --> M4
    M4 --> M5[M5 Journal]
    M5 --> M6[M6 Replay + recovery]
    M4 --> M7[M7 Simulator]
    M4 --> M8[M8 Postgres + admin API]
    M7 -. profile file .-> M8
    M6 --> M9[M9 gRPC + end-to-end]
    M8 --> M9
    M6 --> M10[M10 Back-testing]
    M7 --> M10
    M8 --> M10
    M9 --> M11[M11 Observability]
    M10 --> M12[M12 Benchmarks + README]
    M11 --> M12
    M12 --> V1((V1 complete))

    V1 --> M14[M14 Snapshots]
    M14 --> M15[M15 Hot keys]
    M14 --> M16[M16 Kafka outcomes]
    V1 --> M13[M13 Gradual rollout]
    M14 --> M17[M17 Backfill]
    M15 & M16 --> M19[M19 Dashboards + alerts]
    M13 & M17 & M19 --> M20[M20 Final write-up]
    M20 --> V2((V2 complete))
    V2 -. maybe later .-> M18[M18 LLM assistant]
```

**Reading the diagram:** M1 (counters) and M3 (rule language) don't depend on each other. If you get stuck on one, you can switch to the other. In V2, snapshots come first, because everything that is added to a shard later must also be in its snapshots.

---

## 4. Version 1 milestones

### M0 · Repo skeleton

**Goal:** an empty but fully wired project where `./gradlew build` and CI are green and local infrastructure starts with one command.

**Read first:** [design §15](03-design-doc.md#15-tech-stack-and-repository-layout), [ADR-001](adr/ADR-001-java-and-gradle.md), [12 Security §7](12-security-and-privacy.md).

**Tasks:**
- [x] Gradle (Kotlin DSL) multi-module build: `prahari-core`, `prahari-server`, `prahari-sim`, `prahari-bench`, plus `proto/`. Java 25 toolchain.
- [x] Shared dependency versions in one place (a Gradle version catalog).
- [x] Test libraries wired in: JUnit, jqwik, AssertJ. JaCoCo coverage report.
- [x] Formatting with Spotless (a Java formatter), checked in CI so style never comes up in review.
- [x] A build check that `prahari-core` has no Spring or web-framework dependency (NFR-13), for example an ArchUnit test.
- [x] GitHub Actions CI: build, test, formatting check, coverage report.
- [x] `deploy/docker-compose.yml` with Postgres, Prometheus, Grafana and Redis, published on `127.0.0.1` only, passwords from `.env`.
- [x] `.gitignore` (including `.env`, `logs/`, journal folders), `.env.example` with placeholders.
- [x] Secret scan (gitleaks) in CI and Dependabot config (NFR-11).
- [x] README stub with "how to build" and a link to `docs/`.
- [x] Empty `docs/adr/` with the ADR template.

**Done when:**
- [x] `./gradlew build` passes locally and in CI.
- [x] `docker compose up` starts all four services, and Postgres accepts a connection.
- [x] A deliberately misformatted file fails CI; a test commit with a fake secret fails the secret scan (NFR-11).
- [x] Adding a Spring dependency to `prahari-core` fails the build (NFR-13).

**Demo:** a merged PR with a green CI run; `docker compose ps` showing healthy services.

**Interview story this unlocks:** "I set up a multi-module build where the core engine is kept framework-free by a test, not just by good intentions."

---

### M1 · Counters

**Goal:** a correct, allocation-free sliding-window counter library for count, sum, distinct and pair counters, proved against a simple reference implementation.

**Read first:** [design §7](03-design-doc.md#7-counters-in-detail), [ADR-010](adr/ADR-010-twelve-bucket-windows.md), [ADR-011](adr/ADR-011-money-as-paise.md), [08 Test plan](08-test-plan.md).

**Tasks:**
- [x] Window as a ring of 12 buckets; 1-minute, 1-hour and 24-hour windows (5 s, 5 min, 2 h buckets). Bucket boundaries line up with multiples of the bucket size from the Unix epoch ([08 Test plan](08-test-plan.md) D-2).
- [x] Bucket chosen from the **event timestamp**, never the wall clock. Rollover when a later event arrives; stale buckets zeroed before reuse.
- [x] Out-of-order events: older than the newest bucket but inside the window go into their correct bucket; older than the whole window are dropped and counted.
- [x] Counter types: count, sum (in paise, `long`), distinct (per-bucket sets of 64-bit hashes, capped at 10,000 per key, reports `saturated`).
- [x] Entity keys `user`, `device`, `payee` and pair `user→payee`, hashed to 64-bit values; primitive-keyed map (Agrona or fastutil).
- [x] "Read then add" as one operation: return values before the event, then apply it.
- [x] A **reference implementation**: a deliberately simple, slow version (for example a list of events, filtered with the same bucket boundaries). It must use the same 12-bucket precision as the real one, otherwise the two will disagree by design.
- [x] jqwik property tests: random event sequences (including out-of-order ones), compare real vs reference after every event.
- [x] A first JMH micro-benchmark for update + read.

**Done when:**
- [x] Count, sum and distinct work for all four key kinds (FR-14, FR-15): unit tests.
- [x] Property test: thousands of random sequences, real and reference always agree, for all three windows (FR-16).
- [x] Read-then-add returns history before the event (FR-17): unit test.
- [x] Distinct counter caps at 10,000 and reports saturated (FR-21): unit test.
- [x] Events older than the window are dropped and counted: unit test.
- [x] Update and read paths allocate nothing (NFR-7): allocation test (JFR or an allocation-counting test harness).

**Demo:** the property tests running thousands of cases green; a JMH number for one update + read.

**Size:** M

**Interview story this unlocks:** "How I built bucketed sliding windows, why 12 buckets, and how property tests against a reference implementation caught a bug my hand-written tests missed."

---

### M2 · Shards and queues

**Goal:** N shard owner threads, each with a bounded MPSC queue, applying "read then add" messages with no locks, proved correct under heavy concurrent stress.

**Read first:** [design §5–6](03-design-doc.md#5-threading-model), [ADR-003](adr/ADR-003-single-owner-shards.md), [09 Benchmark plan](09-benchmark-plan.md).

**Tasks:**
- [x] Shard: owner platform thread running a loop (take message → read and update counters → reply). Nothing else touches its data.
- [x] Key → shard routing: `hash mod N`. N defaults to half the CPU cores, at least 2.
- [x] Per-shard `shardSeq`, increased by one per applied event and returned in every reply.
- [x] Idle strategy: spin, then yield, then park. (M4 added: a sender wakes a parked shard.)
- [x] One queue interface, three implementations: `ArrayBlockingQueue` (baseline), JCTools `MpscArrayQueue` (reference), and a **hand-written bounded MPSC ring buffer**.
- [x] `offer` returns "full" immediately, never blocks (needed for load shedding, FR-9).
- [x] Eviction sweep inside the shard loop, in small steps between messages: remove keys with no events for 26 hours of event time (FR-20).
- [x] A single-step "process one message" shard method, so tests can drive a shard without its thread ([08 Test plan](08-test-plan.md) D-12).
- [x] A lock-based counter store (for the M12 comparison: "why not locks?").
- [x] Stress tests: many producer threads, millions of messages; check nothing lost, nothing duplicated, per-producer order kept.
- [x] JMH benchmark of the three queues; pick the default.

**Done when:**
- [x] Stress test (for example 8 producers × 10 million messages) passes for all three queues: every message consumed exactly once, per-producer order preserved.
- [x] A full queue rejects `offer` immediately (FR-9 building block): unit test.
- [x] Concurrent read-then-add from many threads on one key gives exactly the expected totals and a gap-free `shardSeq`: concurrency test.
- [x] Idle keys are evicted and memory stops growing (FR-20): memory test.
- [x] Shard loop allocates nothing per message (NFR-7): allocation test.
- [x] Queue benchmark results recorded in the [benchmark plan](09-benchmark-plan.md); the default queue chosen. If our ring buffer isn't clearly correct, JCTools becomes the default ([design §17](03-design-doc.md#17-risks-and-open-questions)), and that's written up.

**Demo:** the stress test output; a chart comparing the three queues.

**Size:** L

**Interview story this unlocks:** "I wrote a bounded lock-free MPSC ring buffer, stress-tested it against JCTools, and can explain memory ordering, false sharing and why single-owner shards need no locks."

---

### M3 · Rule language

**Goal:** a compiler that turns rule text into an immutable, versioned rule set of fast Java lambdas, with clear errors and a list of the counters each rule needs.

**Read first:** [04 Rule language spec](04-rule-language-spec.md), [design §10](03-design-doc.md#10-rules-lifecycle-and-hot-swap), [ADR-004](adr/ADR-004-own-rule-language.md), [12 Security T-3](12-security-and-privacy.md).

**Tasks:**
- [x] Lexer (text → tokens) with line and column tracking.
- [x] Hand-written recursive-descent parser (tokens → syntax tree).
- [x] Type checker (numbers, money, booleans, entities; catches "amount compared to true").
- [x] Feature catalog: every request field, counter and profile field a rule may use, with its type.
- [x] Compiler: syntax tree → tree of small lambda objects. No text interpretation per request, no bytecode generation.
- [x] Feature plan: per checkpoint, the exact counters and profile fields needed (FR-29).
- [x] Size limits from the spec (rule length, nesting depth, nodes, rules per set).
- [x] Rule set object: immutable, versioned, rules per checkpoint, feature plan, configuration (time limit, fallback threshold).
- [x] Golden tests: a folder of rule files with expected results or expected error messages.
- [x] Fuzz tests: random and deeply nested input.

**Done when:**
- [x] Valid rules compile and evaluate correctly on hand-built facts (FR-26): golden tests.
- [x] Syntax errors report line and column (FR-27): golden tests.
- [x] Type errors are rejected with a clear message (FR-28): golden tests.
- [x] The feature plan lists exactly the counters and profile fields used (FR-29): unit test.
- [x] Fuzzed and deeply nested input only ever produces compile errors, never a crash, hang or stack overflow (FR-30): fuzz test.
- [x] The rule set carries time limit and fallback threshold (FR-10): unit test.

**Demo:** compile a file of sample rules (one for each fraud scenario); show a friendly error message with a caret under the bad token.

**Size:** L

**Interview story this unlocks:** "I wrote a small compiler (lexer, parser, type checker, closure compilation) and can explain why I didn't use SpEL, MVEL or Drools, and how the language can't run arbitrary code."

---

### M4 · Decision pipeline (in-process)

**Goal:** a plain-Java `decide(request)` call that runs the full decision flow (sequence, plan, scatter-gather, decide) with a hard deadline, load shedding, idempotency and atomic rule-set swaps.

**Read first:** [design §3, §11, §12](03-design-doc.md#3-one-decision-step-by-step), [ADR-006](adr/ADR-006-attempt-counters.md), [ADR-012](adr/ADR-012-virtual-threads-for-requests.md).

**Tasks:**
- [x] Sequencer: `AtomicLong` global sequence plus receive time from an injectable clock.
- [x] Configuration snapshot: current rule set and profile set held in `AtomicReference`s, read **once** per request.
- [x] Profile store: immutable map plus version, with defined defaults for missing profiles. (Loaded from test data here; Postgres comes in M8.)
- [x] Planner: rule set's feature plan → list of keys → grouped by shard.
- [x] Scatter-gather: one message per shard involved; wait for replies until the deadline (on virtual threads).
- [x] Decider: live rules → strictest action wins; reasons = matched live rule IDs; shadow rules evaluated and recorded only; rule-set version, profile version and decision ID on every decision.
- [x] Pipeline built as separate steps (stamp → reserve journal slot → scatter → gather → decide) that a test can call one at a time, as well as run normally ([08 Test plan](08-test-plan.md) D-12).
- [x] Journal-queue slot reserved before any shard is contacted; no free slot → `FALLBACK_OVERLOAD`, no counter touched ([design §11](03-design-doc.md#11-time-limit-fallback-and-load-shedding)). The journal writer itself comes in M5; here the slot comes from a bounded hand-off queue.
- [x] Fallback: `FALLBACK_TIMEOUT` when the deadline passes; `FALLBACK_OVERLOAD` when a shard queue or the journal queue is full; threshold logic per checkpoint.
- [x] Partial overload: if a later shard queue is full, messages already accepted by other shards are still applied and journaled.
- [x] Late shard replies: accepted; the record is handed to the journal only after every accepted shard message has replied, so every `shardSeq` is kept.
- [x] Idempotency cache (Caffeine, 10 minutes): concurrent duplicates share one future; same `requestId` with a different payload returns an error.
- [x] Only counters in the current rule set's plan are maintained.
- [x] Fault-injection hooks object passed in at construction (slow down or stall a shard, stall the journal), with a do-nothing production implementation ([08 Test plan](08-test-plan.md) D-13).

**Done when:**
- [x] Returns one of the four actions for both checkpoints (FR-1); empty reasons mean `ALLOW` (FR-2); strictest wins (FR-3); version and decision ID present (FR-4): unit tests.
- [x] Publishing rule sets in a tight loop during load never produces a decision that mixes two rule sets (FR-5): concurrency test.
- [x] Shadow matches are recorded but never change the decision (FR-6): unit test.
- [x] A stalled shard produces `FALLBACK_TIMEOUT` within the time limit (FR-7, FR-8): fault-injection test.
- [x] A full shard queue or journal queue produces `FALLBACK_OVERLOAD` immediately (FR-9): load test.
- [x] Repeated and concurrent duplicate `requestId`s give one evaluation and one counter change (FR-11, FR-12): concurrency test.
- [x] Blocked attempts are still counted (FR-18); unused counters aren't kept (FR-19): unit tests.
- [x] Profile swap is atomic (FR-23); missing profiles use defaults (FR-25); profile version recorded (FR-24): tests.
- [x] A first engine-only latency number (towards NFR-2) recorded.

**Demo:** a small program that runs 100,000 in-process decisions with the sample rules and prints the action mix and p99 latency; then the same with one shard stalled, showing fallbacks.

**Size:** L

**Interview story this unlocks:** "Scatter-gather across shards with a hard deadline and load shedding, rule-set hot swap with one `AtomicReference`, and idempotency where concurrent duplicates share one future."

---

### M5 · Journal

**Goal:** every decision is written durably to append-only segment files with group commit, and can be read back with corruption and torn writes detected.

**Read first:** [design §9](03-design-doc.md#9-the-journal), [06 Data and storage](06-data-and-storage.md), [ADR-005](adr/ADR-005-journal-group-commit.md), [07 Failure modes](07-failure-modes.md).

**Tasks:**
- [x] Binary record format: length, type, payload, CRC32C (exact layout in [06](06-data-and-storage.md)).
- [x] Encoder and decoder for `DECISION` records (all fields listed in [design §9](03-design-doc.md#9-the-journal)).
- [x] Journal writer thread: bounded queue in, batch writes, fsync every 5 ms or 256 records, whichever comes first.
- [x] The record is written after every accepted shard message has replied, however late; `shardSeq = -1` only for a shard that died, after which the journal is flushed and the engine restarts (the restart itself comes with the server, M9) ([design §11](03-design-doc.md#11-time-limit-fallback-and-load-shedding), [07](07-failure-modes.md) FM-SHD-1).
- [x] Bounded writer queue: the M4 slot reservation now reserves a real journal slot. A full queue means `FALLBACK_OVERLOAD`; a record is never silently dropped.
- [x] Hourly segment files and retention (delete segments older than 7 days).
- [x] Reader: sequential iteration, length and CRC checks; stop cleanly at a torn record at the end of the last segment; report a bad record in the middle as corruption.
- [x] Journal inspect command: print a decision by `requestId` or sequence number (used by the runbook in [11 Observability](11-observability.md)).
- [x] Crash test harness: start a process writing decisions, kill it hard (`kill -9` / `taskkill /F`), then read the journal.
- [x] Fault injection: truncate a segment at a random byte; flip a random bit.

**Done when:**
- [x] Every decision appears in the journal with all required fields (FR-38): integration test.
- [x] Truncated last record is skipped; mid-file damage is reported (FR-39): fault-injection tests.
- [x] After a hard kill, at most the last group-commit interval of decisions is missing (NFR-5): crash test, repeated many times.
- [x] Journal write throughput and fsync timings recorded in the benchmark plan.

**Demo:** run the in-process engine, kill it hard mid-run, then use the inspect command to show the last decisions that made it to disk.

**Size:** M

**Interview story this unlocks:** "Group commit: trading at most 5 ms of crash durability for far fewer fsyncs, why that's fine for risk counters but not for a ledger, and how CRCs detect torn writes."

---

### M6 · Replay, recompute and crash recovery

**Goal:** replaying the journal reproduces every live decision and every live counter value exactly, and a restarted Prahari rebuilds its state from the journal before serving.

**Read first:** [design §8 and §13](03-design-doc.md#8-exact-replay-the-per-shard-sequence-trick), [ADR-007](adr/ADR-007-per-shard-sequence.md).

**Tasks:**
- [x] **Facts replay:** re-evaluate each record's recorded facts with its recorded rule set; compare with the recorded decision.
- [x] **Recompute:** rebuild counters by replaying each shard's events in `shardSeq` order; compare with the facts each live decision recorded.
- [x] Counters that weren't live: recompute in global-sequence order, marked "recomputed (not live)".
- [x] Shard-count change: replay each boot with the shard count it had, then move the finished counters to the shards that own the keys now ([06](06-data-and-storage.md) §3.10 says why events are not re-routed).
- [x] **Prove the problem is real:** a test that replays in *global* sequence order and shows it mismatches under concurrent load. This is the best evidence for the interview story.
- [x] Startup recovery: load rule set and profiles → replay the last 24 hours into the shards → rebuild the idempotency cache from the last 10 minutes → only then accept requests. (`Recovery` in `prahari-core`. Loading from Postgres comes with M8, opening the port last with M9.)
- [x] Determinism test that runs on every build: random concurrent traffic, then facts replay and recompute, zero mismatches allowed.
- [x] Seeded simulation harness (TS-11) with `DETERMINISTIC` and `REAL_THREADS` modes, built on the single-step shard method, the step-by-step pipeline and the fault hooks ([08 Test plan §5](08-test-plan.md#5-the-seeded-simulation-harness-ts-11)).

**Done when:**
- [x] Facts replay matches 100% of recorded decisions (FR-40, NFR-4): determinism test.
- [x] Recompute matches 100% of recorded counter values (FR-41, NFR-4): determinism test.
- [x] Global-order replay is shown to mismatch (supports [ADR-007](adr/ADR-007-per-shard-sequence.md)): test.
- [x] After a hard kill and restart, counters equal the pre-crash state minus at most the last commit interval (FR-44): recovery test.
- [x] Duplicate `requestId`s from the last 10 minutes are still recognised after restart (FR-13): recovery test.
- [x] Recovery of a 24-hour journal of 5 million decisions takes under 60 s (NFR-8): measured, 14 to 16 s with made-up requests, 32 s with simulated traffic ([09](09-benchmark-plan.md) §7). Re-checked in M12.
- [x] Recompute works after changing the shard count: test.

**Demo:** run traffic, kill, restart, and show counters matching; show the determinism test reporting "N decisions replayed, 0 mismatches" next to the global-order test's mismatches.

**How to run it:** `./gradlew :prahari-sim:recoveryDemo`, `:prahari-core:test --tests '*DeterminismTest'`, `:prahari-core:simulate --args="--seeds 1000"`, `:prahari-bench:recoveryBenchmark`.

**Found on the way:**
- The simulator found a real bug on its eighth seed: if a crash loses the *first* event a shard handled in that boot, replay did not notice the hole.
- Switching a shard to the new rule set's counters during recovery looks harmless, but breaks exact replay when a counter is dropped and later comes back. It now waits for the first message, as after any publish.
- A record can be durable although an earlier event of the same shard is not. Its counters can't be repeated exactly, so replay marks it "after a loss".
- The first requests after a start take longer than 20 ms on a cold JVM and get the fallback. M9 should warm the engine up before it opens the port.

**Size:** L

**Interview story this unlocks:** "The per-shard sequence trick: why replaying in global order silently disagrees with reality, and how I proved exact replay with a test that runs on every build."

---

### M7 · Simulator, labels and profiles

**Goal:** a seeded traffic generator that plays honest users and the four fraud scenarios, writes ground-truth labels separately, and generates matching profile data.

**Read first:** [10 Simulator spec](10-simulator-spec.md), [PRD §8](01-product-requirements.md#8-fraud-scenarios-the-system-must-catch-simulated).

**Tasks:**
- [x] Population of users, devices and payees with synthetic IDs.
- [x] Honest behaviour model.
- [x] Fraud scenarios: account takeover, money mule, card testing, payee-add spree.
- [x] Labels file keyed by `requestId`, written separately into the labels folder with a unique name per run, and never sent to the engine ([06](06-data-and-storage.md) §7).
- [x] Profile history generation, written to a file (imported into Postgres in M8).
- [x] Seed-based randomness: same seed, same traffic.
- [x] Open-loop rate control: requests follow a fixed schedule and don't wait for replies (needed later to avoid coordinated omission, see [glossary](glossary.md)).
- [x] In-process driver that calls the M4 engine directly (gRPC comes in M9): one in real time with threads and time limit, one that runs a simulated day on a single thread.
- [x] Sample rule set: at least one rule per fraud scenario (`StandardRules`, the ten V1 examples from [04](04-rule-language-spec.md) §13).
- [x] The older demos and the recovery benchmark use the simulator instead of their own made-up requests.

**Done when:**
- [x] All four scenarios plus honest traffic are generated at a configurable rate (FR-48): tests.
- [x] Labels are in a separate file and absent from engine requests (FR-49): test.
- [x] Profiles are generated for every user and payee (FR-50): test.
- [x] Two runs with the same seed produce identical traffic (FR-51): test.

**Demo:** a simulated run with the sample rules, printing how many requests of each scenario got each action. A run of 10 minutes works, but is too short for a mule to collect 20 payers, so the demo simulates a day.

**How to run it:** `./gradlew :prahari-sim:trafficDemo`. All options: [10 Simulator spec §12](10-simulator-spec.md#12-cli-usage).

**Found on the way:**
- With "new device" meaning "the very first request from it", two of the example rules could never match, because they look at a *later* payment. A device is now new for 24 hours, and a payee until the first payment ([10](10-simulator-spec.md) D-13).
- If all small shops were busy every evening, they would make up to half of all traffic. Their busy hours now have a fixed share (D-12).
- Cutting takeover payments off at ₹1,00,000 would have made most of them exactly ₹1,00,000. A rule could then "detect" the simulator instead of the fraud.
- The slowest answers, open since M4, come mostly from garbage collection pauses of the default collector ([09](09-benchmark-plan.md) §7.3). M9 should choose the server's collector with that in mind.
- The planned check "median live amount close to the average in the profile" can't pass for skewed amounts. The test now compares averages with averages.

**Size:** M

**Interview story this unlocks:** "To measure detection, not just speed, I built a labelled traffic generator with four fraud patterns. Labels never reach the engine, so the results are honest."

---

### M8 · Postgres and admin API

**Goal:** analysts can manage rules, publish, roll back and reload profiles through a key-protected REST API, with everything stored in Postgres.

**Read first:** [05 API spec](05-api-spec.md), [06 Data and storage](06-data-and-storage.md), [design §10](03-design-doc.md#10-rules-lifecycle-and-hot-swap), [12 Security §6](12-security-and-privacy.md).

**Tasks:**
- [x] Spring Boot app in `prahari-server`; core engine wired in as plain Java objects.
- [x] Flyway migrations for the tables in [06](06-data-and-storage.md) §2 (rules, rule versions, mode changes, rule sets, profiles, back-test jobs/results). No API key table.
- [x] Rules: create, edit (new version each time), change mode, list, history.
- [x] Validate endpoint (compile without publishing).
- [x] Publish: compile all `SHADOW` + `LIVE` rules; all or nothing; validate configuration ranges; save; swap; warn about cold-start counters.
- [x] Rule-set versions list and rollback.
- [x] Profile import (`prahari-sim profiles --load-postgres`, with `COPY`) and reload endpoint.
- [x] API key filter: `name:SHA-256-hash` pairs read at startup from an environment variable or an external config file (no Postgres table), constant-time compare; `generateApiKey` task.
- [x] Audit log for every state-changing action.
- [x] `GET /api/v1/health` with `STARTING` / `UP` / `DEGRADED` / `DOWN` ([05](05-api-spec.md#h1-health) H1). Only the `prometheus` actuator endpoint exposed.
- [x] On startup, load and compile the latest published rule set.
- [x] Integration tests with Testcontainers (real Postgres in Docker).

**Done when:**
- [x] All rule, publish, rollback, profile-reload and health endpoints work (FR-46): API tests.
- [x] Only `SHADOW` and `LIVE` rules run (FR-31); edits create versions (FR-32): API tests.
- [x] A publish with one broken rule changes nothing (FR-33): API test.
- [x] A publish takes effect for the next request with no restart (FR-34): integration test.
- [x] Rollback to any earlier version works (FR-35): API test.
- [x] Time limit and threshold change with publish and are range-checked (FR-10): API test.
- [x] Profiles load from Postgres at startup and on reload, atomically, with a version (FR-22, FR-23, FR-24): integration tests.
- [x] Every admin route returns `401` without a valid key (FR-47, NFR-11): security test.

**Demo:** with `curl`: create a rule → validate → publish → see the new version used → roll back. Show the audit log lines.

**How to run it:** fill in `.env` (see the [README](../README.md#run-the-server)), then `./gradlew :prahari-server:bootRun`.

**Found on the way:**
- The planned lock for publishes, a Postgres advisory lock inside the transaction, is not enough. It ends with the commit, and the swap comes after it, so the newer of two publishes could swap first. One lock in the process now covers both ([06](06-data-and-storage.md) §2.5).
- `now()` in Postgres is the start of the transaction. A change that waited for a lock would look *older* in the history than the change it waited for. All defaults are now `clock_timestamp()`.
- All tests passed, and still the server could not connect to the database from Docker Compose. Java on that computer used the old time zone name `Asia/Calcutta`; the `postgres:17` image refuses it, while the smaller image used in the tests accepted it. The server and the simulator now run in UTC, and the tests use the same image as Docker Compose.
- "Prahari doesn't start without a rule set" would have made the very first start impossible. It now publishes an empty rule set.
- Loading 421,500 profiles of 200,000 simulated users takes 0.7 s; one profile takes 114 bytes of memory.

**Size:** L

**Interview story this unlocks:** "Safe live changes: publish compiles everything or nothing, the swap is one atomic reference, and immutable versions make rollback a one-line operation."

---

### M9 · gRPC decision server and end-to-end

**Goal:** the simulator talks to a running Prahari over gRPC, and the whole system works end to end.

**Read first:** [05 API spec](05-api-spec.md), [ADR-008](adr/ADR-008-grpc-for-decisions.md), [design §5](03-design-doc.md#5-threading-model).

**Tasks:**
- [x] `.proto` file for the decision API in `proto/`; generated Java code.
- [x] grpc-java server on port 9090, request handlers on virtual threads.
- [x] Map gRPC requests to engine calls and back; error codes for invalid requests and idempotency conflicts.
- [x] Maximum message size 64 KB.
- [x] Startup order: recovery (M6) finishes before the port opens; health shows `STARTING` until then.
- [x] Warm-up before the port opens: on a cold JVM the first requests miss the 20 ms limit (seen in M6).
- [x] Choose the garbage collector for the server: the default one paused the M7 demo for up to 22 ms, ZGC for less than 0.1 ms ([09](09-benchmark-plan.md) §7.3).
- [x] Simulator gRPC client mode.
- [x] End-to-end test: Postgres (Testcontainers) + server + simulator.
- [x] First end-to-end latency run at a moderate rate.

**Done when:**
- [x] FR-1, FR-2 and FR-4 pass as API tests over gRPC.
- [x] Idempotency conflicts return the documented error: API test.
- [x] No response is later than the time limit + 1 ms under load (NFR-3): load test. *It failed here:* 11 to 49 of 200,000 answers were later. Finished in M12, with a changed target.
- [x] Decision port stays closed until recovery finishes: integration test.
- [x] End-to-end test passes in CI.

**Demo:** `docker compose up`, start Prahari, run the simulator against it, watch decisions stream; restart Prahari mid-run and watch it recover.

**Found on the way:**
- **Retries can keep a server down.** At 5,000 requests per second, one slow moment made calls fail, each failed call was sent three times, and the server never recovered. The client now stops retrying while most calls fail ([05](05-api-spec.md) §2.7).
- **One gRPC connection is one network thread.** At 5,000/s that thread was 62% busy while the rest of Prahari was idle, so a short pause could turn into a long outage. With 4 connections, freezing the server for 1 second costs 1 second of answers and no more.
- **The first requests timed out although their shards had answered.** Giving the shard threads a higher priority ended that: no fallbacks in 7 of 7 runs, against 44 to 792 in 6 of 7 runs before.
- **A dead shard ended the process with exit code 0.** The thread that calls `System.exit` was a daemon by inheritance, so Java could end first. Only a test with a real process could find this.
- Killed in the middle of a run at 1,000 requests per second, Prahari recovered 17,487 decisions in 0.3 s.

**Size:** M

**Interview story this unlocks:** "Why decisions use gRPC and Spring is only for admin; why request handlers are virtual threads while shards are platform threads."

---

### M10 · Back-testing and per-rule detection report

**Goal:** an analyst can ask "what would this rule have done last week?" and get per-rule matches, frauds caught and honest users affected, without slowing live traffic.

**Read first:** [design §8](03-design-doc.md#8-exact-replay-the-per-shard-sequence-trick) (warm-up, non-live counters), [05 API spec](05-api-spec.md), [10 Simulator spec](10-simulator-spec.md).

**Tasks:**
- [x] Back-test job API: create (time range + candidate rules), status, result, cancel.
- [x] Back-test worker: one low-priority thread, its own private counter store, never the live shards.
- [x] Warm-up: start replay before `from`, by the longest window that must be rebuilt.
- [x] Per rule: use facts replay when recorded facts are enough, recompute otherwise; mark "recomputed (not live)" counters in the report.
- [x] Join with simulator labels: the request may name a labels file by plain file name, read from the configured labels folder ([05](05-api-spec.md) B1). Labels are joined into the report only and never enter the engine or the journal. Report frauds caught (per scenario) and honest requests affected.
- [x] Store results in Postgres.
- [x] Per-rule detection report (Markdown or CSV) for a simulator run.
- [x] Measure live p99 with and without a running back-test.

**Done when:**
- [x] Back-test reports matches per rule, plus caught/affected when labels exist (FR-42): integration test.
- [x] Back-test results for a rule that was live equal what it actually did live: test.
- [x] Live p99 doesn't rise noticeably while a back-test runs (FR-43): benchmark, number recorded. *Inside Prahari +4% at 5,000/s. End to end +11%, where 10% is allowed, measured with a sender that was itself late. Again in M12: inside no difference, end to end no clear one.*

**Demo:** write a new mule rule, back-test it over the last hour of simulated traffic, and show "caught X% of mule fraud, affected Y% of honest requests".

**Found on the way:**
- **Low priority is not enough.** A back-test on a core of its own still raised live p99 by a fifth at 5,000 requests per second. Now it works a quarter of the time ([09](09-benchmark-plan.md) §7.2, entries 19 and 20).
- **A counter that was recorded for only part of the range** must be rebuilt for all of it. Mixing both would put a jump into the middle of the result.
- **A simpler rule can be much worse.** "10 different payers in an hour" catches 72% of mule payments. Without its two profile conditions it catches not one more, and stops every fourth honest payment ([10](10-simulator-spec.md) §11.4, on simulated traffic).

**Size:** M

**Interview story this unlocks:** "Honest back-testing: point-in-time correct replay, so a new rule is judged on exactly what was known at each moment."

---

### M11 · Observability

**Goal:** Prahari exposes the V1 metrics, structured logs and a basic Grafana dashboard, without slowing the hot path.

**Read first:** [11 Observability](11-observability.md).

**Tasks:**
- [x] Bind the core's stats to Prometheus in `prahari-server`: the core counts in plain numbers, and the server reads them when Prometheus asks.
- [x] All V1 metrics from the [catalog](11-observability.md), with the chosen histogram buckets.
- [x] Structured JSON logging; `prahari.audit` logger; rate-limited fallback summary.
- [x] Prometheus config in `deploy/` scraping `/actuator/prometheus` every 5 seconds.
- [x] Basic "Overview" and "Shards & Journal" dashboards as JSON in `deploy/grafana/dashboards/`, auto-provisioned.

**Done when:**
- [x] Latency histograms, decisions by action, shadow matches, fallbacks, queue depths and journal lag are visible in Prometheus (NFR-10): a test that scrapes the endpoint and checks every catalog name exists, plus a manual check in Grafana.
- [x] Allocation test still passes with metrics on (NFR-7).
- [x] Series count stays bounded after traffic from 10,000 different users (no high-cardinality labels): test.
- [x] No per-decision log lines under load: test or manual check of log volume.

**Demo:** Grafana under simulator load; publish a rule set and point at the annotation line.

**Found on the way:**
- **A document that is never checked goes wrong.** Fifteen metrics that other documents rely on were missing in the catalog. Now a test reads the catalog and compares it with the running server, in both directions.
- **A percentile can lie because of its buckets.** The p99 of the commit delay showed 10 ms where 8 were true ([09](09-benchmark-plan.md) §7.3).
- **A count that starts at 1 is invisible.** `rate()` sees no increase when a series appears, so the first fallback would not show. Every known label value now starts at 0, for each rule as soon as it is published.
- **Totals must survive a rule change.** When a publish removed the last counter of a table, its totals disappeared with it, which looks like a restart.
- **A test must also end when it fails.** Two planted bugs did not make a test fail but hang, because it released a blocked shard only at its very end.

**Size:** M

**Interview story this unlocks:** "How I instrumented a hot path without allocating, and why you never put `userId` in a metric label."

---

### M12 · Benchmarks, results write-up and README

**Goal:** honest, reproducible performance numbers with baselines, and a README that lets anyone understand, run and verify the project.

**Read first:** [09 Benchmark plan](09-benchmark-plan.md), [PRD §7](01-product-requirements.md#7-how-well-know-it-worked-success-metrics).

**Tasks:**
- [x] Load harness: open-loop, HdrHistogram, timing from the *intended* send time (no coordinated omission).
- [x] Engine-only benchmark (JMH) and end-to-end benchmark at 5,000 requests/second.
- [x] Baselines: Redis counters, lock-based shards, `ArrayBlockingQueue`.
- [x] Proof that the hot path allocates nothing: an exact count of the bytes per thread (TS-10), not a JFR recording, which only takes samples.
- [x] Memory test with 200,000 active users.
- [x] Recovery-time measurement.
- [x] Scripts that run each benchmark and record hardware, OS, JDK version and flags.
- [x] Charts (latency percentiles, baselines comparison, queue comparison). Recovery time is one number, so it has none.
- [x] Results section in the benchmark plan, including surprises and any revised targets with reasons.
- [x] CI runs the build on Windows, macOS and Linux.
- [x] README: what it is, architecture diagram, key design ideas, charts, how to run, how to reproduce, honest limits.
- [x] Draft resume bullets from measured numbers only.

**Done when:**
- [x] End-to-end p99 measured at 5,000 req/s (NFR-1) and engine-only p99 measured (NFR-2), against targets or with revised targets explained.
- [x] At most 1 in 10,000 responses later than the time limit + 1 ms (NFR-3): 2 and 6 of 200,000. *The target was "none", which no program that waits can keep on an ordinary operating system* ([09](09-benchmark-plan.md) §7.4).
- [x] Choose the garbage collector again, with a full heap: ZGC, clearly.
- [x] Heap under 2 GB with 200,000 users (NFR-6): about 710 MB.
- [x] No allocation on the shard path for existing keys (NFR-7): 0 bytes. New keys make the tables grow, which costs about 110 bytes per request at 5,000/s.
- [x] Recovery under 60 s (NFR-8): 21 to 22 s.
- [x] Every benchmark has a script and recorded environment (NFR-12).
- [x] Coverage of `prahari-core` ≥ 80% (NFR-13): 95% of the lines, and the build fails below 80%.
- [x] Builds and tests pass on all three operating systems (NFR-14).
- [x] In-memory counters vs Redis compared and charted ([PRD §7](01-product-requirements.md#7-how-well-know-it-worked-success-metrics)).

**Demo:** the README itself, and one command that reproduces the headline benchmark.

**Found on the way:**
- **Two of the ideas behind the design did not hold.** Shards are not faster than locks here, and more shards change nothing up to 20,000 requests per second. The shards stay for the order of events ([ADR-003](adr/ADR-003-single-owner-shards.md)).
- **The benchmark found three real problems:** a counter table that stood still for 145 ms while it grew, a distinct count that became 350 times as expensive for a big merchant, and answers that were late because the operating system wakes threads late. All three are fixed.
- **Most surprises were in the measuring, not in the engine:** a sender that lost its processor, a server shared by all runs, a probe that took 4 seconds, other programs on the same laptop. Sender lag, recorded in every run, gave nearly all of them away.

**Size:** L

**Interview story this unlocks:** "How I benchmarked honestly: coordinated omission, baselines, recorded hardware, and the number that surprised me."

**After M12: mark V1 complete and tag `v1.0`.** Take a break before starting V2.

---

## 5. Version 2 milestones

Each V2 milestone adds one advanced feature on top of a finished, measured V1.

### M13 · Gradual rollout and segments

**Goal:** a live rule can apply to a stable percentage of users and/or one segment, with users outside the rollout evaluated as shadow.

**Tasks:**
- [x] `rolloutPercent` (0–100) and `segment` filter on live rules, in the API and Postgres.
- [x] Stable bucketing: in rollout if `hash(ruleId, userId) mod 100 < rolloutPercent`.
- [x] Users outside the rollout get the rule evaluated as shadow.
- [x] Metric comparing in-rollout vs outside matches: the live and shadow series of `prahari_rule_matches_total`, plus the percentage itself.
- [x] Replay and back-tests handle rollout correctly. Membership is a pure hash of `userId` and `ruleId`, so replay can recompute it exactly.

**Done when:**
- [x] Roughly the configured percentage of users is in the rollout, and a user who is in at 10% is still in at 50% (FR-36): `RolloutTest`.
- [x] Segment filter limits the rule to that segment (FR-36): `RolloutTest`, `DecisionStepsTest`.
- [x] Determinism tests still pass, with partial rollouts and a segment in their rules.

**Demo:** roll a rule out 1% → 10% → 100% and watch the in/out comparison panel.

**Size:** S

**Interview story this unlocks:** "Gradual rollout with stable hashing so users don't flip in and out as the percentage grows."

### M14 · Snapshots and fast recovery

**Goal:** recovery loads the latest per-shard snapshot and replays only the journal after it, at least 5× faster than full replay.

**Tasks:**
- [x] A snapshot of every shard, every 5 minutes, labelled with `shardSeq`.
- [x] Snapshot file format ([06](06-data-and-storage.md) §6).
- [x] Recovery: latest valid snapshot per shard + journal after that `shardSeq`; fall back to an older snapshot or full replay if one is damaged.
- [x] Measure the per-shard pause while snapshotting.

**Done when:**
- [x] Snapshot recovery gives the same counters as full replay (FR-45): `RecoveryTest`, and 1,000 simulated days with random crashes.
- [x] Snapshot recovery is at least 5× faster than full replay (NFR-9): 0.95 s instead of 24.3 s for a day, about 25× ([09](09-benchmark-plan.md) Experiment 9).
- [x] Snapshot pause is measured and documented: 0.1 ms for one message, at most 0.31 ms. *It does not show up in the tail-latency chart*, not even with 100 times as many snapshots as usual.

**Demo:** side-by-side recovery timings, with and without snapshots.

**Found on the way:**
- **A snapshot can know too much.** A crash may take the last milliseconds of the journal, while a snapshot has already counted those decisions. Such a snapshot looks perfect, and would make every later replay differ from the live counters. Recovery leaves it out and takes the one before.
- **All shards or none.** The time goes into reading the journal, and all shards share it. One missing snapshot means reading the whole day anyway.
- **CI found a slow start that no local run showed.** In the first ten minutes of a journal, recovery thought that the snapshots were too old and replayed everything. The counters were right, only the time was not.
- **The journal needs no record about snapshots.** Everything recovery wants to know is in the header of the snapshot.

**Size:** M

**Interview story this unlocks:** "Snapshots without stopping: the shard copies its counters in small pages between messages, and saves a page before an event changes it. So the snapshot shows one exact moment, and no message waits longer than 0.3 ms."

### M15 · Hot keys

**Goal:** detect keys taking a disproportionate share of traffic, and split count/sum counters for flagged hot keys across shards.

**Tasks:**
- [x] Per-shard top-K table (Space-Saving method).
- [x] Metrics by rank and an admin endpoint listing current hot keys.
- [x] Configured hot payees split into one part per shard. *Not as first planned:* a payment uses only one part, and the parts tell each other their sums every 10 ms ([ADR-013](adr/ADR-013-split-payees-exchange-sums.md)).
- [x] Distinct counters stay unsplit and saturate; mule rules check `saturated`.
- [x] Load test with one giant payee, before and after splitting ([09](09-benchmark-plan.md) Experiment 11).

**Done when:**
- [x] A synthetic hot key is detected and shown in metrics (FR-56): `HotKeysTest`, `HotKeyApiTest`.
- [x] After splitting, the hot shard's queue depth and the p99 drop (FR-57): load test, charted. *Only with shards that are slowed down on purpose:* fallbacks fall from 77% to none. With the real ones, the hot shard is 1.9% busy at 20,000 requests per second, so there is nothing to improve.
- [x] Determinism tests still pass with split keys: `DeterminismTest`, and split payees in all 1,000 simulated days.

**Found on the way:**
- **The textbook split does nothing here.** "Write one part, read all parts" helps counters that are written often and read seldom. Every payment reads the payee's counters, so every shard would get as many messages as the hot one had.
- **The problem was smaller than expected.** A shard is so fast that one payee with 60% of all payments does not slow it down on this laptop. The load test had to slow the shards down to show the effect, and says so.
- **The exchange between the parts is journaled like a payment.** Without that, a replay could not know what each part knew at which moment.

**Demo:** the "messages per second per shard" panel with one shard spiking, then evened out after the split.

**Size:** M

**Interview story this unlocks:** "Handling a hot key: detection with Space-Saving, splitting sums across shards, and why distinct counters can't be split by adding."

### M16 · Kafka outcome feed, blocklists and late events

**Goal:** Prahari consumes payment outcomes from Kafka, keeps outcome counters and blocklists, and handles late events correctly, all with exact replay.

**Tasks:**
- [x] Kafka added to Docker Compose; `payment-outcomes` topic.
- [x] Simulator emits outcomes, some of them late (`--outcomes`, `--report-delay`; [10](10-simulator-spec.md) §9.5).
- [x] Consumer thread turns outcomes into shard messages; `OUTCOME` journal records that carry the Kafka partition and offset ([06](06-data-and-storage.md) §3.7).
- [x] Outcome counters available in the rule language: `success_sum`, `failed_count`, `chargeback_count`.
- [x] `FRAUD_CONFIRMED` adds device and payee to the blocklist. *The planned `BLOCKLIST_CHANGE` journal records are not needed* (see below).
- [x] An admin can look at the blocklist and remove an entry ([05](05-api-spec.md) §3.10).
- [x] Late events go into their event-time bucket if inside the window; older ones dropped and counted.
- [x] Kafka offsets committed only after the journal record is durable. On restart, the consumer resumes from the highest journaled offset + 1 per partition ([08 Test plan](08-test-plan.md) D-10).
- [x] Recovery, snapshots, replay and back-tests include outcomes and the blocklist.

**Done when:**
- [x] All four outcome types are consumed (FR-52): `OutcomeFeedTest`, with a real Kafka.
- [x] Rules can use outcome counters (FR-53): golden files of the compiler, `OutcomeFeedTest`.
- [x] Confirmed fraud blocklists the device and payee (FR-54): `OutcomeFeedTest`.
- [x] Late events land in the right bucket or are dropped and counted (FR-55): `CounterTablePropertiesTest`.
- [x] Killing Prahari between consume and journal write loses no outcome: `OutcomeCrashTest` kills the process, `SimulationTest` crashes at every kind of moment.
- [x] Determinism tests still pass with outcomes in the journal: `DeterminismTest`, and 1,000 simulated runs.

**Found on the way:**
- **The blocklist needs no place in the journal's order.** The plan had a record for every change and a flag inside the shard. But a decision already writes down each fact it used. Treating the blocklist like the profiles (Postgres, a copy in memory, a recorded fact) made a record type, a recovery step and an exception in the eviction disappear.
- **"Exactly once" is one write, not a protocol.** The outcome and its place in the feed are the same journal record. There is no moment at which one exists without the other, so there is nothing to repair after a crash.
- **The order of the writes to Postgres and the journal matters.** Postgres first: then a crash in between only repeats an insert that changes nothing. The other way round, a confirmed fraud could be missing from the list for ever. And repeating must not undo what an analyst removed meanwhile, so the table remembers which payment brought which entry.
- **The simulation found two endless waits in itself,** both in the moment when a shard dies while something else waits for it. Every wait in it has a limit now, and says what it was waiting for.
- **The 64-counter limit became real.** With only V1's functions there are 42 possible counters; now there are 69.

**Demo:** a simulated chargeback arriving hours late and changing a counter in the right bucket; a confirmed fraud blocking the next payment from that device.

**Size:** L

**Interview story this unlocks:** "Kafka delivers at least once, but a counter must count once: the outcome and its offset are one journal record, so the journal says where to go on, not Kafka. Late events go where they happened, and each window decides for itself."

### M17 · Backfill

**Goal:** a new counter can be filled from journal history before the rule using it goes live, so it doesn't start cold.

**Tasks:**
- [x] Backfill job on the back-test worker: read the journal and find what a new counter has missed.
- [x] Message that adds the missing values to the live shards, key by key.
- [x] `BACKFILL` journal record. *It holds the values themselves; the planned `BACKFILL_MARKER` would have made every replay compute them again.*
- [x] Block promotion to `LIVE` until backfill finishes, unless the analyst explicitly skips it.

**Done when:**
- [x] After backfill, the counter equals what it would have been had it been live all along (compared with recompute) (FR-37): integration test.
- [x] A rule needing an un-backfilled counter can't go `LIVE` without an explicit skip: API test.
- [x] Determinism tests still pass across a backfill.

**Demo:** publish a rule with a new counter, backfill, and show it matching correctly from the first minute instead of after 24 hours.

**Size:** M

**Interview story this unlocks:** "A new counter must get its history while traffic goes on, and count nothing twice. I don't look for the moment where live counting began. I build the counter twice from the journal, as it should be and as it is, and send the difference. That makes the job safe to repeat after a crash."

### M18 · LLM rule assistant and eval set (later)

**Goal:** an analyst describes a rule in plain English and gets a compiled, back-tested `DRAFT`, never a live rule.

**Tasks:**
- [ ] Choose the provider and write an ADR.
- [ ] One client class wrapping the provider; key from an environment variable.
- [ ] Prompt builder: description + rule-language spec + feature catalog + synthetic examples only ([12 Security T-17](12-security-and-privacy.md)).
- [ ] Compile the output; on failure, retry once with the compiler error.
- [ ] Save as `DRAFT`, start a back-test automatically, show results and a warning before `SHADOW` is allowed.
- [ ] Guard: generated rules can never go straight to `LIVE`.
- [ ] Evaluation set of 50+ prompts with expected rules; report compile-pass rate and match rate.

**Done when:**
- [ ] A description produces a `DRAFT` rule (FR-58): API test.
- [ ] A generated rule can't reach `SHADOW` without compiling and a shown back-test, and never `LIVE` directly (FR-59): API test.
- [ ] Eval report with compile-pass and match rates over 50+ prompts (FR-60).
- [ ] Prompts contain no journal, profile or ID data: test.

**Demo:** type "flag payees receiving money from more than 20 different people in an hour", get a rule, its back-test, and the eval report.

**Size:** M

**Interview story this unlocks:** "Using an LLM safely in a risk system: untrusted output, compiler as the guardrail, back-test before shadow, never auto-live, and an eval set to measure it."

### M19 · Polished dashboards and alerts

**Goal:** production-style dashboards and alerts, with each alert rehearsed against its runbook entry.

**Tasks:**
- [x] Polish both dashboards; add V2 panels (rollouts, snapshots, backfills, hot keys, outcome feed).
- [x] `deploy/prometheus/alerts.yml` with the alerts in [11 Observability §6](11-observability.md), and tests for them that CI runs.
- [x] A "game day": cause each problem on purpose (stall a shard, fill the disk, publish a bad rule, flood requests) and check that the alert fires and the runbook steps fix it.

**Done when:**
- [x] Every alert in the table has fired at least once in a rehearsal ([11 §9](11-observability.md#9-game-day)).
- [x] Every runbook entry was followed at least once and corrected where it was wrong. (Those with an alert. Memory growth and slow back-tests were not rehearsed.)

**Demo:** publish a bad rule, watch `BlockReviewRateSpike` fire, roll back via the API, watch it clear.

**Size:** S

**Interview story this unlocks:** "I ran game days on my own system: broke it on purpose and checked that my alerts and runbook actually worked."

### M20 · Final write-up

**Goal:** V2 results measured, documented and presented as clearly as V1.

**Tasks:**
- [x] V2 benchmarks: snapshot vs full-replay recovery, hot key before/after, outcome lag.
- [x] Update README, ADRs and the [multi-node design](14-multi-node-design.md) with what was learned.
- [x] A blog-style write-up of the two or three most interesting problems.
- [x] Final resume bullets from measured numbers.

**Done when:**
- [x] All V2 FR/NFR checks green (FR-45, FR-52–57, NFR-9).
- [x] V2 results published with reproduce scripts.

**What came out of it:**
- The write-up: [three problems worth telling](15-three-problems.md).
- Outcomes reach the counters about 9 ms after they were sent (p99, [09](09-benchmark-plan.md) Experiment 12).
- A fault that had been there since M9: right after a start, answers went out before the journal could write. A crash test that failed only on CI led to it ([09](09-benchmark-plan.md) §7.3).

**Demo:** the write-up.

**Size:** M

**Interview story this unlocks:** "End-to-end ownership: I designed, built, measured and documented a system, and I can tell you what I'd do differently."

**After M20: tag `v2.0`.**

---

## 6. Definition of done for the whole project

"Done" for Prahari means a stranger can understand it, run it and check every claim. The project is done when:

- [x] **All V1 FR and NFR checks are green** in CI (and all V2 ones, for V2).
- [x] **Benchmark results are published** in the [benchmark plan](09-benchmark-plan.md), each with a script that reproduces it and the recorded hardware, JDK and flags (NFR-12).
- [x] **The README has** an architecture diagram, the key charts, a "how to run" section that works from a clean machine, and an honest "limits" section.
- [x] **ADRs are up to date.** Every decision that changed during building has a new ADR.
- [x] **Docs match the code.** The design doc describes what was built, not what was first planned.
- [x] **Honest resume bullets are drafted from measured numbers.** Every number on the resume appears in the benchmark results. "p99 of 2.8 ms at 5,000 req/s on a laptop, with reproduce scripts" beats "blazing-fast, highly scalable".

---

## 7. Where to use AI coding help, and where to write by hand

AI assistants are useful, but in interviews you'll be asked to explain the hard parts line by line. If an assistant wrote them, you won't be able to. The rule: **AI for scaffolding, you for the core.**

### 7.1 Write by hand

These are the interview deep-dive areas. Type every line yourself. Use AI only to *explain concepts*, *review code you already wrote*, or *suggest test cases*.

| Area | Milestone | Why it must be yours |
|---|---|---|
| Counters: bucket ring, rollover, out-of-order handling, distinct sets | M1 | "How does your sliding window work?" is a guaranteed question. |
| Shard owner loop and idle strategy | M2 | The core of the concurrency story. |
| The MPSC ring buffer | M2 | Memory ordering and false sharing come up in every deep-dive. |
| Journal writer, group commit, reader, CRC, torn writes | M5 | Durability trade-offs are a favourite interview topic. |
| Replay, recompute and the per-shard sequence logic | M6 | The most original part of the design. |
| Scatter-gather with deadline, idempotency with shared futures | M4 | Strongly recommended by hand: tail latency and retries come up often. |
| Rule-language parser and type checker | M3 | Recommended by hand; AI can help write golden test files. |

### 7.2 Fine to use AI help

You still read and understand everything before committing it.

| Area | Milestone |
|---|---|
| Gradle build files, CI workflows, Docker Compose, Dependabot config | M0 |
| Spring controllers, request/response classes, validation annotations | M8 |
| Flyway SQL migrations (after you've designed the tables) | M8 |
| Proto boilerplate and gRPC mapping code | M9 |
| Simulator scaffolding and data generators (you design the scenarios) | M7 |
| Grafana dashboard JSON, Prometheus config, alert YAML | M11, M19 |
| Benchmark result scripts and charts | M12 |
| README formatting and diagrams (from your own notes) | M12, M20 |
| Extra test cases and edge cases for any area | all |

### 7.3 Habits that keep you honest

- If an assistant generated it, **you write the test for it yourself**.
- Never commit code you can't explain. If you can't, delete it and write it again more slowly.
- After finishing each hand-written area, explain it out loud (or in a short note in the PR) as if in an interview. Gaps in the explanation are gaps in understanding.

---

## Decisions made in this document

1. **V2 is everything except M18**, which may come later (§2). M14, M15 and M16 were built before M13, M17 and M19, but the numbers stay as they were.
2. **Simulator profiles go to a file in M7** and are imported into Postgres in M8, so M7 doesn't depend on M8. Before M8, the engine's profile store is loaded from test data.
3. **The journal inspect command is built in M5**, because the runbook ([11 Observability](11-observability.md)) depends on it.
4. **The lock-based counter store is built in M2** (alongside the queues), so it's ready for the M12 comparison.
5. **A test that shows global-order replay mismatching** is part of M6, as evidence for [ADR-007](adr/ADR-007-per-shard-sequence.md).
6. **Cross-platform CI (Windows, macOS, Linux) is added in M12**, not M0, to keep early CI fast. NFR-14 is checked there.
7. **The secret scan and Dependabot are set up in M0**, so NFR-11 holds from the first commit.
8. **In M18, an eval "match" means behavioural equivalence:** the generated rule and the expected rule match exactly the same requests on a fixed recorded journal. This avoids comparing rule text, which can be written many equivalent ways.
9. **Git workflow:** one branch per milestone (`mNN-name`), small commits, a self-reviewed PR into `main`, a tag per milestone (`mNN-done`), `v1.0` after M12 and `v2.0` after M20.
10. **Sizes are S/M/L only**, with no calendar dates, as requested; track actual effort per milestone for future estimates.
11. **Test seams are built with the code they test:** the single-step shard method in M2, the step-by-step pipeline, journal-slot reservation and fault hooks in M4, and the seeded simulation harness (TS-11) in M6 ([08 Test plan](08-test-plan.md) D-12, D-13).
