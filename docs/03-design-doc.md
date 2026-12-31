# 03 · Design doc

> **What is this document?**
> The main technical plan: the parts of the system, how they talk, how data flows, and how each hard problem is solved. Every other technical document goes deeper into one part of this one.
> Often called a **design doc**, **technical spec** or **RFC** (Request for Comments). The typical sections are: context, goals and non-goals, overview, detailed design, alternatives considered, and risks. That's the shape used here.

| | |
|---|---|
| **Status** | Draft v1 |
| **Owner** | Aira Jena |
| **Reviewers** | (ask a senior engineer friend, or post the repo for feedback) |
| **Last updated** | 2026-12-24 |
| **Requirements** | [01 Product requirements](01-product-requirements.md), [02 Requirements spec](02-requirements-spec.md) |

---

## 1. Context

Payment systems must decide in milliseconds whether a payment should happen. Prahari is a single-machine, rule-based risk engine. A payment service sends a request, Prahari gathers facts, runs rules and answers. The *what* and *why* are in the [PRD](01-product-requirements.md). This document is the *how*.

**The four hard problems this design is built around:**

1. **Speed:** gather facts and decide in well under the time limit, even at thousands of requests per second.
2. **Exact replay:** rebuild the exact facts any past decision saw, so back-tests are honest.
3. **Safe live changes:** swap rule sets and profiles while traffic flows, with no decision seeing a mix.
4. **Never stuck:** always answer within the time limit, even when overloaded or partly broken.

---

## 2. The big picture

```mermaid
flowchart LR
    SIM[Simulator<br/>or Hisaab] -- gRPC decide --> ING

    subgraph PRAHARI [Prahari: one Java process]
        ING[Request handler<br/>virtual threads] --> DED[Idempotency cache]
        ING -- scatter --> S0[Shard 0<br/>owner thread]
        ING -- scatter --> S1[Shard 1<br/>owner thread]
        ING -- scatter --> SN[Shard N-1<br/>owner thread]
        S0 & S1 & SN -- gather --> ING
        ING --> RS[(Current rule set<br/>AtomicReference)]
        ING --> PS[(Current profiles<br/>AtomicReference)]
        ING -- record --> JW[Journal writer<br/>thread]
        ADM[Admin API<br/>Spring Boot REST] --> RS
        ADM --> PS
        ADM --> BT[Back-test worker]
    end

    JW --> JF[(Journal files<br/>on disk)]
    BT --> JF
    ADM <--> PG[(PostgreSQL<br/>rules, profiles,<br/>back-test results)]
    PRAHARI -- metrics --> PROM[Prometheus + Grafana]
```

**In words:** one Java process with two doors. The **decision door** (gRPC) serves payment services. The **admin door** (REST) serves analysts. Counters live in memory, split across **shards**. Each shard is owned by one thread. Rules and profiles are immutable objects that are swapped atomically. Every decision is written to a **journal** on disk. Postgres stores things that change rarely: rules, profiles, back-test results.

---

## 3. One decision, step by step

```mermaid
sequenceDiagram
    participant C as Caller
    participant H as Request handler
    participant D as Idempotency cache
    participant S as Shards (1 to 4)
    participant J as Journal writer

    C->>H: decide(requestId, checkpoint, payment details)
    H->>D: seen this requestId?
    alt already seen
        D-->>H: same decision as before
        H-->>C: decision (no counters touched)
    else new
        H->>H: stamp sequence number + receive time
        H->>H: read current rule set and profiles (once)
        H->>H: plan: which counters does this rule set need?
        H->>S: scatter: "read then add" for each needed key
        S-->>H: gather: values before this event + shard sequence numbers
        Note over H: if the time limit is hit: fallback decision
        H->>H: evaluate live rules → decision; shadow rules → logged only
        H-->>C: decision + reasons
        H->>J: decision record (async)
    end
```

**Steps in words:**

1. **Receive.** A virtual thread handles the gRPC request.
2. **Idempotency check.** If this `requestId` was seen in the last 10 minutes, return the stored decision. Don't touch counters (FR-11, FR-12).
3. **Stamp.** Assign a global sequence number and record the receive time. The **receive time is the event's timestamp** for all counters. It is recorded in the journal, so replay uses the same time. The receive clock is **monotonic**: it never goes backwards, even if the computer's wall clock is changed (details in [07 Failure modes](07-failure-modes.md)). Also reserve a slot in the journal writer's queue now. If the queue is full, return the overload fallback before any counter is touched (§11).
4. **Snapshot the configuration.** Read the current rule set and profile set *once*. This whole decision uses only these objects, so it can never see a mix (FR-5, FR-23).
5. **Plan.** The rule set already knows which counters each checkpoint needs (the compiler worked this out, FR-29). Turn that into a list of keys, such as `user:U123` and `payee:P9`, and group the keys by shard.
6. **Scatter.** Send one message to each shard involved (usually 2 to 4 shards). Each message says, per key: "give me the current values, then add this event".
7. **Gather.** Wait for all replies, up to the deadline. Each reply holds the values *before* this event (FR-17) and that shard's sequence number for this event.
8. **Decide.** Look up profile facts. Evaluate live rules, where the strictest action wins (FR-3). Also evaluate shadow rules, but only record their results (FR-6).
9. **Reply** to the caller.
10. **Record.** Once *every* shard that accepted a message has replied, hand the decision record to the journal writer thread (using the slot reserved in step 3). The writer writes records to disk in batches. If the caller already got a fallback because time ran out, the record is still written after the late replies arrive, so the journal always holds every shard's sequence number.

If the deadline passes at step 7, or a shard's queue is full at step 6, Prahari skips straight to the fallback decision (§11).

---

## 4. Components

| Component | Module | What it does |
|---|---|---|
| **Decision server** | `prahari-server` | gRPC server (grpc-java). Runs request handlers on virtual threads. |
| **Idempotency cache** | `prahari-core` | `requestId` → decision, kept for 10 minutes (Caffeine cache). Concurrent duplicates share one in-progress future. |
| **Sequencer** | `prahari-core` | An `AtomicLong` that hands out global sequence numbers. The **decision ID is the global sequence number**. On each boot the sequence starts at max(last journal sequence + 1, current time in microseconds), so IDs never repeat across restarts. Also provides the monotonic receive timestamp through an injectable clock, so tests can control time. |
| **Feature planner** | `prahari-core` | Uses the compiled rule set to say which counter keys and profile fields a request needs, grouped by shard. |
| **Shard** | `prahari-core` | Owns the counters for its keys. One owner thread runs a loop: take a message, read and update counters, reply. Nothing else touches its data. |
| **Counter store** | `prahari-core` | Inside each shard: a primitive-keyed hash map from key to that key's counter windows. |
| **Profile store** | `prahari-core` | An immutable in-memory map of profiles plus a version number. Replaced as a whole on reload. |
| **Rule engine** | `prahari-core` | The compiler (text → compiled rules) and the evaluator (facts → matches). The compiled rule set is immutable and versioned. |
| **Decider** | `prahari-core` | Combines matches into the final action, reasons and fallback logic. |
| **Journal writer** | `prahari-core` | One thread. Collects decision records, writes them to segment files, and calls fsync every 5 ms or 256 records, whichever comes first (group commit). |
| **Journal reader / recompute** | `prahari-core` | Reads segment files, checks checksums, rebuilds counter state. Shared by crash recovery and back-testing. |
| **Back-test worker** | `prahari-core` + `prahari-server` | Runs back-test jobs on a separate low-priority thread with its *own* private counter store, never the live shards. |
| **Admin API** | `prahari-server` | Spring Boot REST: rules, publish, rollback, back-tests, profile reload, health. |
| **Metrics** | `prahari-server` | Micrometer → Prometheus endpoint. |
| **Simulator** | `prahari-sim` | Generates traffic, labels and profile history. See [simulator spec](10-simulator-spec.md). |
| **Benchmarks** | `prahari-bench` | JMH micro-benchmarks and the load harness. See [benchmark plan](09-benchmark-plan.md). |
| **Test hooks** | `prahari-core` | A fault-injection hooks object, passed in at construction, with a no-op implementation in production. The core also exposes a "process one message" method on shards and a step-by-step decision pipeline, so the seeded simulation harness can run everything on one thread, fully reproducibly. See [test plan](08-test-plan.md). |

---

## 5. Threading model

| Thread(s) | How many | Job | May block? |
|---|---|---|---|
| gRPC transport (Netty event loop) | Few (grpc-java default) | Network I/O only | No |
| Request handlers | One virtual thread per request | Steps 1–10 of §3 | Yes (waiting for shards is fine on a virtual thread) |
| Shard owners | N platform threads (default: half the CPU cores, at least 2) | Counter reads and updates | **Never.** No I/O, no locks, no logging on the hot path |
| Journal writer | 1 platform thread | Batch writes + fsync | Yes (disk I/O, but off the request path) |
| Merge (only with split payees) | 1 platform thread | Every 10 ms tells the parts of a split payee about each other (§14.2) | Sleeps between rounds, never waits for a shard |
| Back-test worker | 1 platform thread, low priority | Replays journal for back-tests | Yes |
| Admin (Spring MVC) | Virtual threads | REST requests | Yes |
| Outcome feed (only with Kafka) | 1 platform thread | Reads outcomes, turns them into shard messages (§14.3) | Yes |

**Why virtual threads for requests but platform threads for shards?** Request handlers mostly *wait*: for shards, and for the network. Virtual threads make waiting cheap. Shards do steady CPU work in a tight loop, and they must never be descheduled at a bad moment, so they get dedicated platform threads. Java 25 also fixes the old problem of virtual threads getting stuck inside `synchronized` blocks (JEP 491, fixed in JDK 24). See [ADR-012](adr/ADR-012-virtual-threads-for-requests.md).

**How shards wait for work:** each shard loop spins briefly, then yields, then parks. A sender that finds the shard parked wakes it. An earlier version slept for 1 to 100 µs instead and had no wake-up; on Windows each of those sleeps really took over 1 ms, and that was most of the decision latency ([09 Benchmark plan](09-benchmark-plan.md) §7.3).

**Queues:** each shard has a bounded **MPSC queue** (many request threads put messages in, the shard thread takes them out). V1 builds three versions and benchmarks them against each other: `ArrayBlockingQueue` (baseline), JCTools `MpscArrayQueue` (reference), and our own hand-written bounded MPSC ring buffer. The fastest *correct* one becomes the default. See [benchmark plan](09-benchmark-plan.md).

**Result (M2):** our ring buffer passed the same stress suite as JCTools (8 producers × 10 million messages, plus tiny capacities and 64 producers) and matched its JMH throughput within error, so it is the default. JCTools stays selectable in config. A second reason: on Java 25, JCTools 4.0.7 still uses `sun.misc.Unsafe`, which prints deprecation warnings and is scheduled for removal; our queue uses only `VarHandle`. Numbers are in the [benchmark plan](09-benchmark-plan.md#72-entries).

---

## 6. Sharding: who owns which counter

- Every counter key is a pair `(entityType, id)`, for example `(USER, "U123")`, `(PAYEE, "P9")`, `(DEVICE, "D77")`, or `(PAIR, "U123→P9")`.
- The key is hashed to a 64-bit number. Its shard is `hash mod N`.
- **Each key lives in exactly one shard. Only that shard's thread reads or writes it.** That's the whole concurrency strategy: no locks, no shared mutable data (see [ADR-003](adr/ADR-003-single-owner-shards.md)).
- One decision usually touches 2 to 4 shards (user, device, payee, pair). That's why steps 6–7 scatter and gather.

**Why not share counters between threads with locks?** Locks are simpler to write, but under load, threads wait for each other, and that waiting shows up as tail latency. The benchmark plan includes a lock-based version to measure this difference instead of just claiming it.

**Why not Redis?** A remote store such as Redis or a distributed database is the usual choice for shared counters, but every read is a network trip, and that trip adds directly to payment latency. Keeping counters in the same process removes the network trip. The cost: memory is limited to one machine, and state must be rebuilt after a crash. Prahari benchmarks against a Redis baseline to show the tradeoff (see [ADR-002](adr/ADR-002-in-memory-counters.md)).

---

## 7. Counters in detail

### Types

| Type | What it holds | Example rule use |
|---|---|---|
| `count` | Number of events | `count(user, 1h) > 5` |
| `sum` | Total amount (in paise) | `sum(user, 24h) > 50000` |
| `distinct` | Number of *different* payers, per payee | `distinct_payers(payee, 1h) > 20` |
| Pair `count`/`sum` | Same, for a user→payee pair | `pair_count(user, payee, 24h) == 0` (first payment to this payee) |

### Windows and buckets

Each window is a ring of **12 buckets**:

| Window | Bucket size | Precision |
|---|---|---|
| 1 minute | 5 seconds | ±5 s |
| 1 hour | 5 minutes | ±5 min |
| 24 hours | 2 hours | ±2 h |

**Why 12 buckets?** It's a tradeoff between precision and memory. More buckets give more precise windows but use more memory per key. With 12 buckets, a counter window is 12 `long` values (96 bytes). At 200,000 users with a few counters each, that's tens to hundreds of MB, which fits NFR-6. See [ADR-010](adr/ADR-010-twelve-bucket-windows.md).

**Bucket boundaries** line up with multiples of the bucket size counted from the Unix epoch. For example, 5-second buckets start at :00, :05, :10 and so on.

**Reading a window "as of" time *t*:** sum the buckets whose time ranges fall inside `(t − window, t]`. Here *t* is the later of the request's timestamp and the newest bucket the key has seen, so a request always sees everything its shard applied before it. Old buckets are reused as time moves forward, and stale ones are zeroed before reuse.

**Counters per checkpoint:** a counter can be limited to one checkpoint, for example "payees added in 24 h" (`count(user, 24h, ADD_PAYEE)`). Without that argument, a counter covers the checkpoint of the rule it appears in. See [04 Rule language spec](04-rule-language-spec.md).

**Time comes from the event, not the wall clock.** A bucket is chosen by the event's recorded timestamp. Buckets roll over when an event with a later timestamp arrives. This makes counters **deterministic**: replaying the same events with the same timestamps gives the same state, no matter when the replay runs.

**Slightly out-of-order timestamps:** two requests stamped microseconds apart can reach a shard in either order. An event older than the newest bucket, but still inside the window, is added to its correct bucket. An event older than the whole window is dropped and counted in a metric. (Payments are only a few microseconds out of order. Outcomes can be hours late, see §14.3.)

### Distinct counters

Each payee keeps a set of payer IDs (64-bit hashes), each with the newest bucket that payer was seen in, and the number of payers per bucket. The distinct count for a window is the sum of those numbers. Each key is capped at 10,000 payers; past that, the counter reports `saturated` (FR-21). Exact sets were chosen over approximate structures like HyperLogLog to keep the logic simple and exact at this scale.

### Keys and memory

- Keys are stored as 64-bit hashes in a primitive hash map (no `String` objects on the hot path). With 64-bit hashes, the chance of two real keys colliding at this scale is negligible. The design accepts it, and the doc says so.
- **Only needed counters are kept.** If no active rule uses `sum(device, 24h)`, it isn't maintained (FR-19).
- **Eviction:** a background sweep inside each shard loop, done in small steps between messages, removes keys with no events in the last **26 hours**, measured in event time (FR-20). That's 24 hours plus one 2-hour bucket of grace. Evicting at exactly 24 hours could change what a slightly out-of-order event reads.
- **Allocation-free hot path:** counter windows are pre-allocated arrays, and maps are primitive-keyed. The shard's read-and-update path creates no objects (NFR-7, checked with JFR).

### "Read then add" is one atomic step

The shard handles "give me the values, then add this event" as one message, in one go. Because only the owner thread touches a key, no other event can sneak in between the read and the add. Counters count **attempts**, including blocked payments, because card testing shows up in attempts (FR-18, [ADR-006](adr/ADR-006-attempt-counters.md)).

---

## 8. Exact replay: the per-shard sequence trick

This is the most interesting design problem in Prahari. Read this section carefully.

### The problem

Back-testing must answer: "What would this new rule have decided for last Tuesday's traffic?" To be honest, it must use the counter values each request *actually saw at that moment*. That's called **point-in-time correctness**. The way to get it is to replay recorded facts through the same engine that made the original decisions.

The trap: requests A and B arrive microseconds apart and both touch `payee:P9`. A got global sequence 100 and B got 101. But B's message happened to reach shard 3 first. So B saw the count without A, and A saw the count *with* B. If replay processes events in global-sequence order (A then B), it computes different values than what really happened. **Replay quietly disagrees with reality.**

### The solution

Each shard keeps its own counter, `shardSeq`, which goes up by one for every event the shard applies. The shard returns `shardSeq` with its reply, and the decision record stores the pair `(shardId, shardSeq)` for every shard it touched.

Each key's state depends only on the events applied to *its* shard, in *that shard's* order. So to rebuild exactly what happened, replay each shard's events **in `shardSeq` order**. The global order doesn't matter. Different shards are independent, so they can be replayed separately or in any interleaving.

**Result: recompute reproduces exactly the live counter values (FR-41), regardless of thread timing.** The determinism test checks this on every build.

### Two replay modes

| Mode | What it does | When it's used |
|---|---|---|
| **Facts replay** | Takes the facts recorded in each journal record and evaluates rules on them. Counters aren't rebuilt. Very fast. | Checking that the rule engine is deterministic (FR-40). Back-testing rules that only use facts already recorded. |
| **Recompute** | Rebuilds counter state from the journal's event history, then evaluates rules on the rebuilt facts. | Back-testing rules that need counters not maintained live. Crash recovery. The FR-41 determinism check. |

**What a back-test does.** For each decision in the range it collects the facts of that moment, from the best source there is:

1. **The journal record.** It holds every counter and profile value that any rule read at the time, exactly as the live decision saw them. So a rule that was live gives exactly its live matches again.
2. **The profile version of that decision**, for a profile field that no live rule read. The record names the version, and Postgres keeps the last seven.
3. **Recompute**, for a counter that wasn't recorded in the *whole* range. It has no recorded shard order for this purpose, so it is built in global-sequence order. That's deterministic, but "matches live" doesn't apply to it, because no live decision ever saw these values. The report labels such counters "recomputed (not live)". If only part of the range has the counter recorded, all of it is still recomputed: mixing both would put a jump into the middle of the result.

A first pass over the range evaluates with recorded facts and notes which counters are missing. If none are, that's the result. Otherwise a second pass builds them.

Requests that got a fallback answer are left out: no rule ran on them and no facts were recorded. The result says how many there were.

**Warm-up:** the second pass starts before the range, by the longest window it has to build (at most 24 hours), so every counter is fully warm when the range begins.

**Changing the shard count:** if N changes between runs, recompute still works. Each old shard's stream is internally ordered and its keys are disjoint from other shards' keys. So recompute replays each run with the shard count it had, then moves the finished counters to the shards that own the keys now ([06 Data and storage](06-data-and-storage.md) §3.10 says why it does not re-route the events instead).

---

## 9. The journal

Details of the on-disk format are in [06 Data and storage](06-data-and-storage.md). The key design points:

- **Append-only segment files**, one per hour (for example `journal-2026-12-24T10.seg`). Old segments are deleted after a retention period (default 7 days), which bounds back-tests.
- **Each record:** length, record type, payload, CRC32C checksum. Record types: `DECISION`, `OUTCOME` (§14.3) and `PAYEE_MERGE` (§14.2).
- **A `DECISION` record holds:** global seq, receive time, request fields, the `(shardId, shardSeq)` list, all facts used (counter values, profile fields, request fields), rule-set version, profile version, decision, reasons, shadow matches, and latency.
- **Group commit:** the writer thread drains its queue, writes a batch, and fsyncs every 5 ms or 256 records. **The response to the caller doesn't wait for fsync.** If the process crashes, up to ~5 ms of decisions might be missing from the journal (NFR-5). Counters rebuilt after the crash will be very slightly low. That's acceptable for risk counters, which approximate behaviour, unlike a money ledger, where it would not be acceptable. See [ADR-005](adr/ADR-005-journal-group-commit.md).
- **Ready before the first answer:** creating a file takes several syncs, and Java runs new code slowly. So the first file is created, and the whole path to the disk is warmed up with a throwaway journal, before the decision port opens. Otherwise the first answers after a start wait in memory for 100 ms or more, and a crash at that moment loses all of them ([09](09-benchmark-plan.md) §7.3).
- **Torn writes:** after a crash, the last record may be half-written. The reader checks the length and CRC, and stops at the first bad record at the *end* of the last segment. A bad record in the *middle* of a file is reported as corruption (FR-39).
- **Why files and not Postgres or Kafka?** Appending to a local file is the fastest durable write available. Replay is a sequential read. There's no network and no extra system to run. Postgres keeps the low-volume, queryable data; the journal keeps the high-volume history.

---

## 10. Rules: lifecycle and hot swap

Full language details are in [04 Rule language spec](04-rule-language-spec.md).

- **Writing rules:** analysts create and edit rules through the admin API. Each edit creates a new rule version in Postgres (FR-32).
- **Modes:** `DRAFT` → `SHADOW` → `LIVE` → `DISABLED`. Only `SHADOW` and `LIVE` rules run.
- **Compiling:** the rule text is parsed by a hand-written parser into a syntax tree, type-checked, then turned into a tree of small Java lambda objects. It is *not* interpreted from text on each request, and *not* turned into raw bytecode. The compiler also lists every counter and profile field each rule needs (FR-29). See [ADR-004](adr/ADR-004-own-rule-language.md).
- **Publishing:** the server compiles *all* `SHADOW` and `LIVE` rules into a new **rule set**, an immutable object with a version number, the compiled rules per checkpoint, the feature plan, and the configuration (time limit, fallback threshold). If any rule fails to compile, nothing changes (FR-33). On success, the rule set is saved in Postgres and swapped in with one `AtomicReference.set()`.
- **Why the swap is safe:** each request reads the reference *once*, at step 4, and uses that object until it finishes. Old requests finish on the old rule set and new requests get the new one. No request can see half of each (FR-5). The concurrency test hammers publishes during load and checks every decision's rule-set version against its matched rules.
- **New counters after publish:** if the new rule set needs a counter that wasn't being kept, it starts empty at publish time ("cold start"). The publish response warns about this. Good practice is to keep such rules in `SHADOW` for 24 hours. V2 adds **backfill**, which fills the counter from the journal before the rule goes `LIVE` (FR-37, §14.4).
- **Rollback:** re-publishing an old rule-set version is just another swap (FR-35).
- **Order of a publish:** one lock covers everything from reading the rules until the swap: compile, save in one transaction, swap. A database lock would end with the commit, so two publishes could swap in the wrong order.
- **Startup:** every published rule set is loaded from Postgres and compiled, because the journal may refer to older ones. The latest becomes active. The very first start publishes an empty rule set.

---

## 11. Time limit, fallback and load shedding

- **Deadline:** every request gets a deadline: receive time + the rule set's time limit (default 20 ms). The handler waits for shard replies until 90% of the time limit has passed. The last 10% is for waking up: on an ordinary operating system a waiting thread often wakes a millisecond or two late ([09](09-benchmark-plan.md) §7.3).
- **Fallback:** if that wait ends without all replies, the fallback is `ALLOW` when amount ≤ threshold (default ₹2,000), else `REVIEW`, with reason `FALLBACK_TIMEOUT`. `ADD_PAYEE` falls back to `ALLOW` (FR-8). The decision is still journaled, marked as fallback. The one exception: an overload fallback caused by a full journal queue has no record. It touched no counters, so replay doesn't need it, and it is counted in a metric instead.
- **Late shard replies:** a shard may still apply the event after the deadline passes. That's fine: the attempt *did* happen, so counting it is correct. The caller has already got the fallback. The handler keeps waiting in the background, and writes the journal record only after every accepted shard message has replied (§3 step 10). So recompute stays exact. A shard that accepted a message always replies, unless its thread has died, and a dead shard thread makes the process restart (see [07 Failure modes](07-failure-modes.md)).
- **Load shedding:** queues are bounded, so memory and wait time are bounded too. Prahari returns the fallback immediately with `FALLBACK_OVERLOAD` instead of queueing (FR-9) in two cases:
  - The **journal queue** has no free slot (checked first, at step 3). No counter has been touched yet, so counters and journal stay in step.
  - A **shard queue** is full at step 6. Messages already accepted by other shards for this request are still applied, and their sequence numbers are journaled like any late reply.
- **Journal trouble never blocks a decision.** If the disk is slow or full, the journal queue fills, and requests get the overload fallback until it drains. Prahari never silently drops a record for an event that changed counters.
- **Why this matters:** a risk engine that makes payments slow is worse than none. Payments must never wait on Prahari longer than the time limit (NFR-3).

---

## 12. Idempotency

- The caller sends a `requestId`. Callers retry on timeouts, so the same request can arrive twice.
- **The cache:** a Caffeine cache maps `requestId` → `CompletableFuture<Decision>` and expires entries after 10 minutes. The first request inserts a future with `putIfAbsent`; a duplicate gets the existing future and waits on it. Counters are touched once (FR-11, FR-12).
- **After a restart:** recovery rebuilds the cache from the last 10 minutes of journal (FR-13). The journal is the source of truth.
- **Same `requestId`, different payload** (for example a different amount): Prahari returns an error. This is the standard rule for idempotency keys in payment APIs.

---

## 13. Crash recovery

- **V1:** on startup, before opening the decision port, recovery runs. It loads the rule set and profiles, then replays the last 24 hours of journal into the shards using **recompute** (§8), then rebuilds the idempotency cache, then opens the port. Counters only cover the last 24 hours, so 24 hours of journal is enough. Between recovery and opening the port, Prahari sends 20,000 calls to a throwaway copy of itself (about 3 s). Java runs new code slowly at first, and without this the first real callers would run into the time limit. Target: under 60 s for a 24-hour journal of 5 million decisions (NFR-8). **Measured (M6):** 14 to 16 s. Recovery only adds events; it does not read the counters, which would double that time.
- **V2: snapshots.** Every 5 minutes, each shard saves its counters as they were at one exact `shardSeq`. The shard does this itself, between messages and without a lock, in steps of 256 keys. Before an event changes keys that are not saved yet, the shard saves them first, so the snapshot still shows one moment. Recovery loads the latest snapshot of every shard and replays only the journal events after it. If a snapshot is damaged, or knows events that the journal lost in the crash, recovery uses the one before it, or replays the whole day. Details: [06](06-data-and-storage.md) §6. Measured: [09](09-benchmark-plan.md), Experiment 9.

---

## 14. Version 2 designs

Everything here is built except the assistant (§14.5), which may come later ([plan](13-implementation-plan.md) §2). Snapshots are in §13.

### 14.1 Gradual rollout (FR-36)
A rule can have a `rolloutPercent` (0–100) and a `segment` (for example `txn.merchant_category == "P2P"`).

**Percentage.** A payer is "in" if `hash(ruleId, userId) mod 100 < rolloutPercent`. So:

- The answer never changes for one payer. Nobody is blocked today and allowed tomorrow because of a coin toss.
- A higher percentage only adds payers. Whoever was in at 10% is still in at 50%.
- The rule ID is part of the hash, so two rules at 10% do not both hit the same unlucky tenth.

For a payer outside, a match of the rule is recorded as a shadow match. One metric, `prahari_rule_matches_total`, then shows the rule inside (`mode="live"`) and outside (`mode="shadow"`), side by side, on the same traffic. The hash is only computed after a rule has matched, so a rollout costs almost nothing.

**Segment.** A condition over request fields. Where it is false, the rule does not run at all. It is compiled together with the rule's condition, as `segment && condition`, so the rest of the engine does not know that there are segments. It may not use counters or profiles: a segment says *where* a rule applies, and that should be clear from the request alone.

**Replay.** The journal has no new field. Both values belong to a rule version, a rule set points to rule versions, and every decision record names its rule set. A replay therefore finds the same percentage and works out the same hash. That makes this hash a part of the journal format: it must never change, and a test pins it.

**Back-tests** keep a rule's segment but ignore its percentage. The question there is what the rule does once it is live for everyone.

**Going back.** A step up is a new rule version and a publish. A step back is a rollback to the rule set before, and brings back the percentage it had.

### 14.2 Hot keys (FR-56, FR-57)

**Detect.** Each shard keeps a table of 64 keys (the Space-Saving method: a key without a place takes the one with the lowest count). It looks at one message in eight, starts again every 10 seconds, and publishes at most 10 keys. A reported share is a lower limit. The metric `prahari_hot_key_share` shows shares by rank, and `GET /api/v1/hot-keys` names the keys.

**Why the usual split does not help here.** The textbook answer is `k` sub-keys: write to one, read all of them. But Prahari reads before it adds, for *every* payment ([ADR-006](adr/ADR-006-attempt-counters.md)). Each shard would still get a message for each payment of the hot payee, so nothing would be spread.

**Split.** A payee named in `prahari.split-payees` gets one *part* on every shard. A payment asks only one part, chosen by the payer's hash, and adds to it. Every 10 ms the merge thread tells each part what the other parts have counted since the last time: one count and one sum per 5-second slice and checkpoint. So:

```
payments of the giant payee        every 10 ms
payer U1 ──► part 0 (shard 0) ───┐
payer U2 ──► part 1 (shard 1) ───┼──► merge thread ──► "+37 payments, +₹41,200" to every other part
payer U3 ──► part 2 (shard 2) ───┘
```

- **Messages:** instead of one shard with all `n` payments per second, each of `N` shards gets `n / N`, plus one or two hundred merge messages.
- **What it costs:** a part knows its own payments at once and those of the others some 10 ms later. For a rule about a giant merchant that is nothing. After a crash, a few milliseconds of payments can be missing in the other parts.
- **Replay stays exact.** A merge is an ordinary shard message with a `shardSeq`, and it is journaled (`PAYEE_MERGE`, [06](06-data-and-storage.md) §3.7). Recovery, snapshots and back-tests need no special case for it.
- **Distinct payers can't be merged by adding** (sets don't add). A split payee's payers are not counted at all; the counter reads as saturated at the cap, which is what it would soon be. Mule rules must check `saturated`. That is a pragmatic business answer: huge merchants are not mules.
- **When it is needed:** hardly ever on one machine. At 20,000 requests per second, a payee with 60% of all payments keeps its shard busy for 1.9% of the time. The load test needs shards that are slowed down on purpose to show the benefit ([09](09-benchmark-plan.md), Experiment 11).
- **Only payees, only by configuration, read at the start.** A user or a device with this much traffic is an attack, not a customer; the answer to that is a rule. A payee that is split for the first time starts with empty counters, like a new counter does, and so does one whose number of parts changes with the number of shards.

Why it is built this way: [ADR-013](adr/ADR-013-split-payees-exchange-sums.md).

### 14.3 Outcome feed and blocklists (FR-52 to FR-55)

Prahari decides before the money moves. Later it hears from a Kafka topic what became of the payment: `SUCCESS`, `FAILED`, `CHARGEBACK` or `FRAUD_CONFIRMED` ([05](05-api-spec.md) §4). Rules can count the first three, and a confirmed fraud puts the device and the payee on a blocklist.

**An outcome is an event like a payment.** It goes through the queues of the shards, gets a number from each of them, and the journal gets an `OUTCOME` record. So a replay repeats it at exactly the same place between the payments, and "what did this decision see?" keeps its exact answer. The counters of outcomes are ordinary count and sum counters; only the event that feeds them differs.

**Each outcome counts exactly once,** although Kafka may deliver it twice:

1. One thread reads the feed. It takes the next outcome only when the last one is counted and on its way to the journal.
2. The `OUTCOME` record holds the partition and offset. Counting and remembering the place are therefore *one* write. A crash loses both or neither.
3. After a restart, the journal (and the snapshots) say where to go on. Kafka's own committed offsets are not trusted for that. They are moved forward only when the outcome is on disk, for people who watch the lag.

Prahari takes all partitions itself instead of joining a consumer group: only one process has the counters, so there is nobody to share the work with.

**Late events.** A chargeback may come hours or days after it happened. It goes into the bucket of its **event time** if a window still has that bucket, so each window decides for itself: 24 hours yes, 1 hour no. What is too old for all windows is journaled, counted in a metric, and changes nothing (FR-55). An event time after the time of arrival is a wrong clock and counts as "now".

**The blocklist** is stored like the profiles: Postgres has the truth, a map in memory has a copy, and a decision writes down what it read there. It is not in the shards, because its values need no exact order: a recorded fact is all that a replay needs. The order of writing matters, though: first Postgres, then the map, then the journal record of the outcome. If Prahari dies in between, the feed brings the outcome again, and adding the same entry twice changes nothing.

**What can wait, waits here.** If a shard's queue or the journal is full, the feed waits and tries again; it never pushes a payment aside. If Postgres is away, a confirmed fraud holds up the feed until it can be saved. If Kafka is away, nothing new is heard. Decisions go on in all three cases ([07](07-failure-modes.md) §13).

**One limit.** If a shard dies of a bug while it counts an outcome, that shard's part of the outcome is lost, as it is for payments ([07](07-failure-modes.md) FM-SHD-1).

### 14.4 Backfill (FR-37)
A new counter starts at 0 when its rule is published. For a rule like "more than 20 payers in 24 hours" that means a day of missed frauds. But the journal has every payment of that day, so Prahari can count them afterwards.

**The steps for an analyst:** publish the rule as `SHADOW` (from now on the shards keep its counters), start a backfill, wait until it has succeeded, move the rule to `LIVE`, publish. Moving it to `LIVE` with a counter that is still cold is refused with `409 BACKFILL_REQUIRED`. `skipBackfill: true` does it anyway.

**The hard part: count every event exactly once, while new events arrive.** The shards count the new events; the job must count the ones before, and nothing twice. The obvious plan is to note for every shard at which event it began to count, and to fill in everything before that. It breaks easily: each shard begins at another moment, a counter can be dropped and come back, and a job that stopped half-way has filled some keys and not others.

So the job does not look for a starting point. It reads the journal once and builds the counters **twice** ([ADR-014](adr/ADR-014-backfill-adds-what-is-missing.md)):

```
                       ┌──► counters as if they had always been kept ───┐
journal, last window ──┤                                                ├──► difference = what is missing
                       └──► counters as the shards really counted ──────┘
```

The journal says which rule set each event was decided with, and so which counters the shards kept at that moment. The difference is exactly what is missing, for every key and bucket.

- **Sending it.** A message has the missing values of one counter of one key: the 12 buckets of a count or sum, or up to 500 payers. (A payee with more payers gets several messages.) It goes through the queue of its shard like a payment does, and the shard adds it to its buckets. The shard stops for no longer than for a few payments.
- **Replay stays exact.** The message is journaled as a `BACKFILL` record ([06](06-data-and-storage.md) §3.7) that holds the values themselves. Recovery and back-tests repeat it at the same place, and never have to compute it again from older files that may be gone by then.
- **Running it twice changes nothing.** The second run sees the `BACKFILL` records of the first, so only what is still missing is sent. A job that a restart interrupted simply begins again.
- **Waiting 15 seconds.** A payment that was decided with the old rule set may reach the journal a little after the publish. The job starts reading 15 seconds after the publish; no record is later than that.
- **Split payees** (§14.2): every part gets the counts and sums of the whole payee, as the merges would have given it. Its payers stay uncounted.
- **It runs on the back-test worker,** with the same low priority and the same pauses, and one job at a time.

**Limits.**

- A payee with more different payers in a window than the cap: the shard may have kept other payers than a counter that was always there. Both show the cap and `saturated`, which is what rules look at. While the payers leave the window, the numbers can differ.
- A shard that died of a bug has not counted some events, and the job does not know where they belong. They stay missing, as they are for old counters ([07](07-failure-modes.md) FM-SHD-1).
- The gate is at the change to `LIVE`. If a rule that is `LIVE` already is edited and gets a new counter, the publish only warns (`COLD_COUNTER`). The safe way is to fill it first with a `SHADOW` rule that uses the same counter.

### 14.5 LLM rule assistant (FR-58 to FR-60)
- `POST /api/v1/rules/assist` with a plain-English description.
- The server builds a prompt containing the rule-language spec, the list of available features, and examples, then calls the LLM.
- The result is compiled. If that fails, Prahari retries once and gives the compiler error to the LLM.
- The rule is saved as `DRAFT`, and a back-test is started automatically. The analyst sees the rule, the back-test results and a warning before they can promote it to `SHADOW`. **It can never go straight to `LIVE`.**
- An evaluation set of 50+ prompts measures the compile-pass rate and correctness.
- The provider is chosen at V2 start, behind one client class.

---

## 15. Tech stack and repository layout

| Area | Choice | Why |
|---|---|---|
| Language | **Java 25 (LTS)** | Latest long-term-support release. Virtual threads with the `synchronized` fix, generational ZGC, records, sealed types, pattern matching. ([ADR-001](adr/ADR-001-java-and-gradle.md)) |
| Build | Gradle (Kotlin DSL), multi-module | Clean separation of core from frameworks |
| Decision API | grpc-java + Protocol Buffers | Fast binary protocol; standard for service-to-service calls ([ADR-008](adr/ADR-008-grpc-for-decisions.md)) |
| Admin API | Spring Boot (current stable) | Industry-standard REST; kept off the hot path |
| Database | PostgreSQL 16+, Flyway migrations | Rules, profiles, back-test results |
| Data structures | Agrona or fastutil (primitive maps), JCTools (queue baseline) | No boxing, no allocation on the hot path |
| Caching | Caffeine | Idempotency cache |
| Metrics | Micrometer → Prometheus → Grafana | Standard observability stack |
| Testing | JUnit 5, jqwik (property tests), Testcontainers, AssertJ | See [test plan](08-test-plan.md) |
| Benchmarks | JMH, HdrHistogram, own load harness, JFR | See [benchmark plan](09-benchmark-plan.md) |
| Local infrastructure | Docker Compose: Postgres, Prometheus, Grafana, Redis (benchmark baseline only), Kafka | One command to start everything |
| Outcome feed | Apache Kafka, with its plain Java client | The usual way for a payment system to publish events; can be read again after a crash |
| Later | An LLM API | Rule assistant |

```
prahari/
├── docs/                    ← these documents
├── prahari-core/            ← plain Java: counters, shards, rules, journal, replay. No Spring.
├── prahari-server/          ← Spring Boot app: admin REST + gRPC decision server + wiring
├── prahari-sim/             ← simulator: traffic, fraud scenarios, labels, profile history
├── prahari-bench/           ← JMH benchmarks + load harness + result scripts
├── prahari-proto/           ← Java code generated from proto/, used by server and simulator
├── proto/                   ← .proto files for the decision API
├── deploy/                  ← docker-compose.yml, Prometheus config, Grafana dashboards
└── build.gradle.kts
```

**Money is always integer paise (`long`).** There is no `double` anywhere money is involved, so there are no rounding surprises ([ADR-011](adr/ADR-011-money-as-paise.md)).

**Ports:** gRPC `9090`, admin REST `8080`, metrics at `/actuator/prometheus`.

---

## 16. Alternatives considered

Each line is explained fully in its ADR.

| Decision | Chosen | Rejected | ADR |
|---|---|---|---|
| Language and build | Java 25, Gradle | Java 21, Maven | [001](adr/ADR-001-java-and-gradle.md) |
| Where counters live | In process memory | Redis, a distributed database, Postgres | [002](adr/ADR-002-in-memory-counters.md) |
| Concurrency | One owner thread per shard, message passing | Locks; `ConcurrentHashMap` + atomics; shared reads | [003](adr/ADR-003-single-owner-shards.md) |
| Rule language | Our own small language | SpEL, MVEL, Drools, JavaScript | [004](adr/ADR-004-own-rule-language.md) |
| Journal | Local files, group commit | Postgres table, Kafka topic, fsync per record | [005](adr/ADR-005-journal-group-commit.md) |
| What counters count | Attempts, read-and-add atomically | Successful payments only; separate read and write | [006](adr/ADR-006-attempt-counters.md) |
| Replay order | Per-shard sequence numbers | Global sequence; a global lock | [007](adr/ADR-007-per-shard-sequence.md) |
| Decision transport | gRPC; Spring only for admin | REST for decisions; Spring on the hot path | [008](adr/ADR-008-grpc-for-decisions.md) |
| Intelligence | Rules only; no Flink | ML models; Flink / Kafka Streams | [009](adr/ADR-009-rules-only-no-flink.md) |
| Window precision | 12 buckets per window | Exact per-event timestamps; 60 buckets | [010](adr/ADR-010-twelve-bucket-windows.md) |
| Money type | `long` paise | `double`, `BigDecimal` everywhere | [011](adr/ADR-011-money-as-paise.md) |
| Request threads | Virtual threads (shards on platform threads) | Platform thread pool; fully async callbacks | [012](adr/ADR-012-virtual-threads-for-requests.md) |

---

## 17. Risks and open questions

| Risk / question | Plan |
|---|---|
| The hand-written MPSC queue has a subtle concurrency bug | Stress tests plus comparison with JCTools; if in doubt, ship JCTools as the default and keep ours as a benchmarked experiment. **M2 outcome:** passed TS-09 on every shape, made default; JCTools remains one config switch away (§5). |
| Latency targets are wrong for the laptop | Measure first, adjust targets, record why. **M12 outcome:** see [09](09-benchmark-plan.md) §7.4. |
| Scatter-gather across 4 shards adds too much latency | Measure. Option: put `user` and `pair` keys on the user's shard (shard by user ID). Device keys stay on their own shard, because device rules count across users. Payee keys also stay separate. A request then touches 3 shards instead of 4. Write an ADR if changed. See [14 Multi-node design](14-multi-node-design.md). **M12 outcome:** 2.98 shards per request become 2.44, p99 falls by 2 to 3 µs. Not changed. |
| Recovery takes too long at high rates | Solved by snapshots (§13). Both ways are measured in [09](09-benchmark-plan.md), Experiment 9. |
| Shards on a laptop compete with the load generator for CPU | Run the load generator on a separate machine where possible; always record the setup. |
| A single machine is a single point of failure | Out of scope; see the [multi-node design](14-multi-node-design.md). |

---

## 18. How we'll know it works

- **Correctness:** [08 Test plan](08-test-plan.md): property tests against reference implementations, determinism tests (FR-40, FR-41), concurrency tests for swaps and idempotency, fault injection.
- **Speed:** [09 Benchmark plan](09-benchmark-plan.md): HdrHistogram percentiles with no coordinated omission, comparisons against baselines (Redis, locks, `ArrayBlockingQueue`), JFR allocation checks.
- **Detection:** [10 Simulator spec](10-simulator-spec.md): labelled traffic, with per-rule frauds caught and honest users affected.
