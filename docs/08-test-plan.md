# 08 · Test plan

> **What is this document?**
> How we prove Prahari is correct: which kinds of tests we write, what each one catches, the exact rule (the **invariant**) each important test checks, and which test covers which requirement.
> Often called a **test plan** or **test strategy**. Many teams put a "Testing plan" section inside the design doc; larger projects split it out, as we do here. Some teams also keep a **traceability matrix**: a table from each requirement to the tests that prove it. That table is in §6.

| | |
|---|---|
| **Status** | Draft v1 |
| **Owner** | Aira Jena |
| **Last updated** | 2026-12-24 |
| **Related** | [02 Requirements spec](02-requirements-spec.md), [03 Design doc](03-design-doc.md), [07 Failure modes](07-failure-modes.md), [09 Benchmark plan](09-benchmark-plan.md), [10 Simulator spec](10-simulator-spec.md) |

---

## 1. Why this document matters more than usual

Most portfolio projects say "it works" and show a demo. Prahari's claim is stronger: **replay matches reality exactly, swaps never mix rule sets, retries never double-count, and no answer is ever late.** Those are claims about *every* request, not about one demo. A demo can't prove them. Only tests that hunt for counter-examples can.

So the tests in this document are the evidence behind the project's main claims. In an interview, "here is the test that proves it, and here is a bug it caught" is worth more than any feature.

**Words used a lot in this document:**

| Word | Meaning |
|---|---|
| **Invariant** | A statement that must be true after every run, no matter what. Example: "no decision mixes two rule-set versions". |
| **Reference implementation** | A second, deliberately simple and slow version of a component. It is so simple that it is obviously correct. The real (fast) version is tested by comparing it with the reference on random inputs. |
| **Property-based test** | A test that generates thousands of random inputs and checks an invariant on each one (see [glossary](glossary.md)). We use **jqwik**. |
| **Shrinking** | When a property test fails, jqwik automatically tries smaller and simpler versions of the failing input until it finds the smallest one that still fails. You get a 3-event bug report instead of a 2,000-event one. |
| **Seed** | The starting number for a random generator. Same seed gives the same "random" choices, so a failing run can be repeated exactly. |
| **Fault injection** | Deliberately breaking things inside a test (slow shards, cut-off files, killed processes) to check that Prahari behaves as designed. |
| **Negative control** | A check that the test *can* fail. For example, we deliberately replay in the wrong order and confirm the test notices. A test that can never fail proves nothing. |
| **Flaky test** | A test that sometimes passes and sometimes fails with no code change. Usually caused by real timing. We avoid them by using an injectable clock (below). |

---

## 2. Testing building blocks (shared by many suites)

These are small pieces of test infrastructure. They are built early, in the first milestones of the [implementation plan](13-implementation-plan.md), because almost every suite needs them.

| Building block | What it is | Why we need it |
|---|---|---|
| **Injectable clock** | The design doc's sequencer reads time through a clock interface ([design doc §4](03-design-doc.md#4-components)). Production uses the real clock. Tests use a `SimulatedClock` that only moves when the test says so. | Time-based tests (windows, deadlines, 10-minute idempotency expiry) run instantly and give the same result every time. |
| **Reference counter** | A list of `(timestamp, amount, payerId)` events per key, with a slow "scan the list" read. About 100 lines. Lives only in test code. | The "obviously correct" answer for counter tests (§4.1) and crash tests (§4.7). |
| **Reference rule interpreter** | A slow tree-walking evaluator over the rule syntax tree. Lives only in test code. | The "obviously correct" answer for compiled rules (§4.2). |
| **Fault hooks** | An interface the core calls at a few chosen points: before a shard handles a message, before a shard replies, and when the journal writes or syncs a file. Production passes a do-nothing implementation. Tests pass a `FaultPlan` that can delay, drop or break things. | Fault injection without any `if (testMode)` code in production paths. |
| **Faulty file layer** | A wrapper around the journal's file channel that remembers which bytes were fsynced. On a "simulated power loss" it throws away everything written after the last fsync. It can also cut a file at any byte or flip bits. | Tests the journal's crash behaviour precisely, which a real `kill -9` can't do (see §4.7). |
| **Test rule sets** | Small generated rule sets whose rule IDs carry their rule-set version, for example `V17_LIVE_A`. | Makes "did this decision mix versions?" a simple string check (§4.4). |
| **Seeded traffic generator** | The [simulator's](10-simulator-spec.md) traffic generator, usable as a library inside tests. | Realistic, repeatable request streams for determinism and simulation tests. |

---

## 3. The test pyramid

The **test pyramid** is a common way to plan tests. Many small, fast tests at the bottom. Fewer, slower, bigger tests at the top. Each layer catches a different kind of bug.

```
                 ▲   fewer, slower, broader
                / \
               / E2E\            end-to-end with the simulator
              /------\
             / Fault  \          fault injection, crash tests
            / Stress   \         concurrency / stress, determinism, seeded simulation
           /------------\
          / Integration  \       Postgres (Testcontainers), API contract tests
         /----------------\
        /  Property-based  \     jqwik: counters, rule language, queues
       /--------------------\
      /         Unit         \   plain JUnit: one class, one behaviour
     /________________________\  many, fast
```

| Layer | Tool | What it catches | Rough target | Runs |
|---|---|---|---|---|
| **Unit** | JUnit 5, AssertJ | Wrong logic in one class: strictest-action ordering, fallback amounts at the boundary, default profiles, the counter planner. | 300–400 tests | Every commit |
| **Property-based** | jqwik | Edge cases nobody thought of: window edges, out-of-order timestamps, odd rule expressions, queue wrap-around. | 25–35 properties, 1,000 tries each per commit (more nightly) | Every commit |
| **Integration** | Testcontainers (a library that starts a real Postgres in Docker for the test) | Wrong SQL, broken Flyway migrations, publish/rollback flows, profile load from a real database. And a real Kafka for the outcome feed. | 30–50 tests | Every commit |
| **API contract** | grpc-java in-process server, plain HTTP calls to the running server, a proto breaking-change check (for example `buf breaking`) | The API drifting from the [API spec](05-api-spec.md): wrong field, wrong status code, missing API-key check, an accidental breaking change to the `.proto` file. | 30–40 tests | Every commit |
| **Concurrency / stress** | JUnit + many threads, jqwik for inputs | Race conditions: mixed rule sets, double-counted retries, lost queue messages. | ~15 tests | Short version every commit, long version nightly |
| **Determinism** | Seeded runs + journal replay | Replay that disagrees with reality (FR-40, FR-41). | 2 main suites, hundreds of seeds per commit, thousands nightly | Every commit + nightly |
| **Seeded simulation** | Our own harness (§5) | Bugs that only appear when many things go wrong together: a crash during a publish during a duplicate retry. | 100 seeds per commit, 10,000+ nightly | Every commit + nightly |
| **Fault injection** | Fault hooks, faulty file layer, real process kill | Wrong behaviour when something breaks: late answers, torn journal records, lost decisions after a crash. | ~20 tests | Mostly nightly |
| **End-to-end** | Docker Compose + server + simulator | "Everything works together": gRPC, Postgres, journal, back-test, label join, metrics endpoint. | 3–5 scenarios | Short one every commit, long one nightly |

**Rule of thumb:** when a bug is found at a high layer (end-to-end, simulation), add a test at the *lowest* layer that can reproduce it. Low-layer tests are faster and point straight at the broken class.

**Where tests live:**

| Module | Tests |
|---|---|
| `prahari-core` | Unit, property, concurrency, determinism, journal, queue, allocation, simulation harness. No Spring, no Docker (keeps NFR-13 honest). |
| `prahari-server` | Integration (Postgres), API contract, crash tests (they start the real server as a separate process). |
| `prahari-sim` | Simulator tests (FR-48 to FR-51). |
| Repo root / CI | End-to-end. |

**Tags:** every test has one JUnit tag: `fast` (default), `nightly`, `crash` or `v2`. Gradle runs them with separate tasks: `test`, `nightlyTest`, `crashTest`.

---

## 4. The key test suites

Each suite has an ID (TS-xx) used in the traceability table (§6). For the most important suites we write down the **invariant** in a box, because the invariant *is* the test.

Full suite list:

| ID | Suite | Section |
|---|---|---|
| TS-01 | Unit tests (decider, fallback, profiles, planner, counter basics) | §4.0 |
| TS-02 | Counter correctness | §4.1 |
| TS-03 | Rule language | §4.2 |
| TS-04 | Determinism (facts replay and recompute) | §4.3 |
| TS-05 | Rule-set and profile hot swap | §4.4 |
| TS-06 | Idempotency | §4.5 |
| TS-07 | Deadline, fallback and load shedding | §4.6 |
| TS-08 | Journal and crash recovery | §4.7 |
| TS-09 | Queue implementations | §4.8 |
| TS-10 | Hot-path allocation | §4.9 |
| TS-11 | Seeded simulation harness | §5 |
| TS-12 | Integration (Postgres) | §4.11 |
| TS-13 | API contract | §4.11 |
| TS-14 | End-to-end with the simulator | §4.11 |
| TS-15 | Memory and recovery time | §4.11 |
| TS-16 | Simulator | §4.11 |
| TS-17 | V2 suites (a–g) | §4.10 |

### 4.0 TS-01 Unit tests (the base layer)

Plain JUnit tests, one behaviour each. A few examples so the style is clear:

| Test | What it checks | Requirement |
|---|---|---|
| Strictest action wins | Table test: every combination of matched actions gives the strictest (`BLOCK` > `REVIEW` > `CHALLENGE` > `ALLOW`). No match gives `ALLOW` with empty reasons. | FR-2, FR-3 |
| Fallback boundary | Amount `200000` paise (₹2,000) → `ALLOW`. Amount `200001` → `REVIEW`. `ADD_PAYEE` → `ALLOW`. Reason is `FALLBACK_TIMEOUT`. | FR-8 |
| Shadow never changes the decision | A shadow rule that would `BLOCK` matches; the decision is still `ALLOW`; the shadow match is in the record. | FR-6 |
| Missing profile | A brand-new user gets the defined default values, not an exception. | FR-25 |
| Before-values | The first event for a key reads 0, the second reads 1. | FR-17 |
| Blocked attempts count | A request that ends in `BLOCK` still increments counters. | FR-18 |
| Only needed counters | A rule set that uses only `count(user, 1h)` creates no `sum` or `device` counters. | FR-19 |

### 4.1 TS-02 Counter correctness

**What it protects:** the 12-bucket windows ([design doc §7](03-design-doc.md#7-counters-in-detail)). Window code is full of off-by-one traps: the exact bucket edge, an event that arrives slightly late, a gap longer than the whole window, eviction.

**How:** a jqwik property test feeds the same random event sequence into the real bucketed counter and into the reference counter, then compares every read.

#### What "matches the reference" means

The bucketed counter is **approximate on purpose**. A "1-hour" window with 5-minute buckets really covers "the current bucket plus the 11 before it". Depending on where you are inside the current bucket, that is between 55 and 60 minutes of history. So we can't compare it with an exact sliding window and expect equal numbers.

**We pick this: the reference also buckets.** The reference keeps the full list of events, but when it answers a read it uses the *same bucket rule* as the real counter. Then the two must agree **exactly**, on every read. Exact equality is a much stronger test than "close enough", and it finds bugs at bucket edges instead of hiding them inside a tolerance.

Separately, a second, smaller property documents *how approximate* the bucketing is, by comparing with an exact sliding window and checking a bounded error. That one is about the design's precision (FR-16), not about bugs.

**The bucket rule, written out exactly** (both versions follow it):

1. Bucket size `b` = window ÷ 12 (5 s, 5 min, 2 h). Bucket number of a timestamp `ts` = `floor(ts / b)`. Buckets line up with multiples of `b` counted from the Unix epoch.
2. Each key's window remembers its **head**: the newest timestamp it has seen.
3. When an event with timestamp `ts` arrives, the head becomes `h = max(head, ts)`.
4. The **read** (the "before" value returned to the decision) covers all earlier events of this key whose bucket number is in `[floor(h/b) − 11, floor(h/b)]`.
5. Then the event is **added**, unless its bucket number is below `floor(h/b) − 11`. In that case it is older than the whole window, so it is dropped and the "dropped late events" metric goes up by one.

Step 3–4 means a request sees every event the shard applied before it, even one with a slightly later timestamp. That matches the per-shard order rule in [design doc §8](03-design-doc.md#8-exact-replay-the-per-shard-sequence-trick): "B's message reached the shard first, so A saw the count with B".

> **Invariant TS-02-A (exact match).** For any sequence of events, applied in the given order, every count and sum read of the bucketed counter equals the reference counter's read using the bucket rule above. Distinct reads also match exactly, with the cap rules described below.

> **Invariant TS-02-B (bounded approximation).** Let `exact` be a true sliding window: events with timestamp in `(h − W, h]`. Then `bucketed ≤ exact`, and `exact − bucketed` is at most the number of events in `(h − W, h − W + b]`, a stretch one bucket long. In plain words: the bucketed window can only *miss* events from its oldest edge, never invent events, and it misses at most one bucket's worth.

**What the random generator produces** (each event is a timestamp, an amount in paise, and a payer ID):

| Case | Why it's included |
|---|---|
| Gaps of 0 (same timestamp) | Several events in one bucket. |
| Timestamps exactly on a bucket edge (`ts` a multiple of `b`) | The classic off-by-one. |
| Gaps of exactly `W` and `W ± 1 ms` | The window edge itself. |
| Gaps longer than `W` | Every bucket must be cleared. Stale buckets must be zeroed before reuse. |
| Out-of-order by a little (inside the same bucket) | Normal V1 reordering. |
| Out-of-order across a bucket edge | Goes into an older bucket, still inside the window. |
| Out-of-order by more than the window | Must be dropped and counted, never added. |
| Large amounts (up to ₹1 crore per event) | No overflow in sums. |
| Many payers vs few repeating payers | Exercises distinct counting and the cap. |

**Distinct counter and the cap (FR-21).** In tests the cap is set small (8 instead of 10,000), so the random tests hit it often. The real code reads the cap from configuration, so this needs no special test code. The rules checked:

- While the reference's distinct count in the window is **≤ cap**, the real counter's value equals it and `saturated` is false.
- When the reference's count goes **above** the cap, the real counter reports `saturated = true`. While saturated, only the flag is checked, not the number.
- Once 12 full buckets have passed with the reference count at or below the cap the whole time, the values match exactly again. (Payer IDs not stored while saturated have all aged out by then.)

**Eviction (FR-20).** Eviction must be invisible: removing an idle key must never change any later read.

> **Invariant TS-02-C (eviction is invisible).** Running the same event sequence with eviction switched on and switched off gives identical reads, as long as no event arrives more than 2 hours out of order.

Why the "2 hours" condition? If a key is removed exactly 24 hours after its last event, a slightly late event can still arrive whose window reaches back to the removed data. The fix is a safety margin: a key is evicted only after **24 h + one bucket of the 24-hour window (2 h) = 26 h** of event time with no events (FR-20). V1 reorderings are microseconds, far below 2 hours. This detail came out of writing this test, which is exactly why we write test plans. (See "Decisions made", D-3.)

**Also in this suite:**
- Pair counters (`user→payee`) behave the same as single-key counters (FR-14).
- All three windows (1 min, 1 h, 24 h) are tested with the same property, using their own `b`.
- Each property runs 1,000 tries per commit and 100,000 tries nightly.

### 4.2 TS-03 Rule language

**What it protects:** the parser, the type checker, the compiler that turns rules into lambda trees, and the list of features each rule needs. The language itself is defined in the [rule language spec](04-rule-language-spec.md). This suite tests against that spec.

**Part 1: Parser golden tests (FR-26, FR-27).** A **golden test** keeps a known-good input and its known-good output in files. The test re-runs the input and compares with the saved output.

```
prahari-core/src/test/resources/rules/golden/
├── ato-new-device-big-amount.rule      ← headers, "---", then the condition
├── ato-new-device-big-amount.expected  ← printed syntax tree, checked tree, feature plan
├── err-unclosed-paren.rule
├── err-unclosed-paren.expected         ← the exact error text with line, column and caret
└── ...
```

A `.rule` file starts with optional headers (`id:`, `checkpoint:`) and any number of `expect:` lines, then a `---` line, then the condition exactly as an analyst writes it. Each `expect:` line names a result and the facts to evaluate on, for example `expect: MATCH txn.amount=1000001 device.is_new=true`; unset facts take their missing value. So one file checks the parser, the error text *and* the evaluation.

- About 60 golden files: every grammar feature at least once, plus every error message the compiler can produce. (M3 shipped 99: the spec's examples E1 to E15 and W1 word for word, every V1 example rule from spec §13, every grammar feature and every compiler error.)
- Error outputs must include line and column (FR-27).
- When a change is intended, regenerate the files with `./gradlew :prahari-core:test -PupdateGolden` and review the file diff in the commit. The diff *is* the review.

**Part 2: Type-error tests (FR-28).** A table of rules that must fail, each with the expected message. Examples: comparing an amount with `true`, adding a string to a number, a counter with an unknown window, an unknown field, a rule whose condition is not a boolean.

**Part 3: Safety tests (FR-30, NFR-11).** Rules that try to escape the language must be rejected at compile time: anything that looks like a Java class or method call, extremely deep nesting, and extremely long rule text. The limits are defined in the [rule language spec](04-rule-language-spec.md). The test also checks that evaluation never writes anything: the facts object given to a compiled rule is read-only.

**Part 4: Evaluation property tests.** This is the strongest part.

> **Invariant TS-03-A (compiler = interpreter).** For a random well-typed expression and a random set of facts, the compiled lambda tree and the slow reference interpreter return the same result.

- A jqwik generator builds random **well-typed** expressions from the grammar: comparisons, `&&`/`||`/`!`, arithmetic on amounts, counter references, profile fields, missing values.
- Another generator builds random facts, including missing profiles (FR-25), zero, very large amounts, and `saturated` distinct counters.
- Both evaluators run. Results must be equal. If the language defines an evaluation error case, both must produce the same error.

> **Invariant TS-03-B (round trip).** For a random expression, `parse(print(expr))` gives back the same syntax tree.

This catches printer and parser bugs together, and keeps golden files trustworthy.

> **Invariant TS-03-C (feature list is exact).** For a random rule, the compiler's list of needed counters and profile fields (FR-29) is exactly the set of features the expression mentions. Not one more, not one fewer.

If the list has one too few, a counter is never maintained and the rule silently reads zero. That would be a nasty production bug, so it gets its own property.

### 4.3 TS-04 Determinism (FR-40, FR-41, NFR-4)

**Built as:** `DeterminismTest`, on top of `ThreadedRun` and `ReplayCheck` in `core.replay`.

**What it protects:** the project's headline claim. Replay must give exactly what happened live. Read [design doc §8](03-design-doc.md#8-exact-replay-the-per-shard-sequence-trick) first; this suite tests the per-shard sequence trick.

**The setup of one run:**

1. Pick a seed. From it, choose: shard count (1 to 8), request-thread count (1 to 64), number of requests (2,000 per commit run, 20,000 nightly), and a rule set (random rules from the TS-03 generator plus the standard fraud rules).
2. Generate traffic with the seeded traffic generator, using a small population so keys collide often. Collisions are where ordering bugs hide.
3. Run the engine in-process with real shard threads and a real journal. Many request threads send at once.
4. **Deliberately reorder shard delivery.** A fault hook adds a random short delay (0 to 200 µs of spinning) before each message is put on a shard queue. This makes requests reach shards in an order very different from their global sequence numbers, which is exactly the trap from design doc §8.
5. Stop the engine cleanly (all journal records flushed).
6. Run both checks below on the journal.

> **Invariant TS-04-A (facts replay = live, FR-40).** For every journal record, evaluating the recorded facts with the recorded rule-set version produces the same decision, the same reason codes in the same order, and the same shadow results.

For a record marked as fallback, rules were never evaluated. Replay instead re-applies the fallback logic (FR-8) to the recorded amount and threshold and checks that it gives the recorded decision (D-4).

> **Invariant TS-04-B (recompute = live, FR-41).** Rebuilding counters from the journal, replaying each shard's events in `shardSeq` order, gives exactly the counter values each live decision recorded, for every key and window in every record.

**Extra checks in the same suite:**

| Check | Why |
|---|---|
| **Negative control:** replay in *global* sequence order instead of shard order, and confirm that at least some seeds now **disagree**. | Proves the reordering in step 4 really happens and the test can see an ordering bug. If global order always agrees, the test isn't testing anything. |
| **Changing shard count:** recompute a journal written with 4 shards into an engine with 2 or 8 shards. | [Design doc §8](03-design-doc.md#8-exact-replay-the-per-shard-sequence-trick) says this works. Prove it. |
| **Recompute twice:** run recompute two times. | Same output both times. Catches hidden use of wall-clock time or hash-map iteration order. |
| **Late shard replies:** add slow-shard faults so some decisions fall back, then run TS-04-B. | Design doc §11 says recompute stays exact because a record is written only after every accepted shard message has replied, however late. Prove it: every record has every `shardSeq`, and recompute matches. A `shardSeq = -1` can only come from a dead shard thread; recompute must *flag* such a record, never silently replay it wrong (D-5). |
| **Partial overload:** shrink one shard's queue so some requests are rejected after other shards already accepted their messages. | The accepted messages are still applied and journaled, so recompute matches (design doc §11). A request rejected before any message was queued leaves no counter change. |

**Result (M6, 2026-12-27):** 200 seeds, 400,000 decisions, 2.85 million counter values: **0 mismatches** in shard order. The negative control on the same journals: **335,796 mismatches** in global order, in 197 of the 200 seeds.

**How many runs:** 200 seeds per commit (about 20 seconds). `-Dprahari.determinism.seeds=N` changes it. 5,000 seeds nightly. Every failing seed is printed and can be re-run alone (§5.4).

### 4.4 TS-05 Rule-set and profile hot swap (FR-5, FR-10, FR-23, FR-34)

**What it protects:** "a decision uses exactly one rule set, even if a new one is published mid-request".

**How the test proves "no mix".** The trick is to make every rule *say which rule set it belongs to*:

- Rule set version `v` contains 5 live rules with IDs `V{v}_LIVE_A` … `V{v}_LIVE_E` and 2 shadow rules `V{v}_SHADOW_A`, `V{v}_SHADOW_B`.
- Every one of these rules has a condition that is always true (for example `count(user, 1h) >= 0`), so every rule matches every request.
- Each rule set also has its own fallback threshold, equal to `v × 100` paise, so the configuration is "tagged" too (FR-10).

So a correct decision made with rule set 17 has exactly these reasons: `V17_LIVE_A` to `V17_LIVE_E`. Anything else is a bug that we can see with a string check.

**The run:**

1. Start load: 32 request threads sending as fast as they can.
2. At the same time, a publisher thread publishes versions 1, 2, 3, … continuously (one publish every 1 ms, or as fast as compile allows) for 30 seconds per commit run, 10 minutes nightly.
3. A slow-shard fault makes some requests take several milliseconds, so many requests are "in flight" across a publish. That's where a mix would happen.
4. After the run, check every decision and every journal record.

> **Invariant TS-05-A (no mix).** For every decision with recorded rule-set version `v`:
> 1. Every reason code starts with `V{v}_`. **A decision whose reasons carry more than one version tag fails the test.**
> 2. All five live rules of version `v` are present (no *partial* rule set).
> 3. All shadow results carry the tag `V{v}_`.
> 4. If the decision is a fallback, it used threshold `v × 100` paise.

> **Invariant TS-05-B (takes effect immediately, FR-34).** Any request that *starts* after a publish call has returned uses that version or a newer one.

**Profiles (FR-23) work the same way.** Each profile load `p` sets a field `testTag = p` on every profile. Profile reloads run continuously during load. Each journal record holds the profile fields it used and the profile version, so the check is: every profile field `testTag` in the record equals the record's profile version.

**Why this is convincing in an interview:** the test doesn't trust the code's own "version" field alone. It checks the *contents* of the decision against the version, so a bug where the version field is right but the rules came from elsewhere is still caught.

### 4.5 TS-06 Idempotency (FR-11, FR-12, FR-13)

| Test | Steps | Invariant |
|---|---|---|
| **Concurrent duplicates (FR-12)** | 50 threads send the *same* `requestId` with the same payload at the same moment (all released by one latch). Repeat 1,000 times with different IDs. | Exactly **one** evaluation: counters went up by exactly 1, exactly one `DECISION` record is in the journal, and all 50 callers got an identical decision (same decision ID). |
| **Sequential retry (FR-11)** | Send a request. Send it again 1 s, 5 min and 9 min 59 s later (simulated clock). | Same decision each time. Counters unchanged after the first. |
| **Expiry** | Send again at 10 min + 1 s (simulated clock). | Treated as a new request (the window in FR-11 is 10 minutes). |
| **Different payload** | Same `requestId`, different amount. | An error is returned and counters are unchanged ([design doc §12](03-design-doc.md#12-idempotency)). |
| **Retry after restart (FR-13)** | Send 10,000 requests. Stop the engine cleanly. Start it again (recovery runs). Re-send all 10,000. | Every retry returns the original decision. Counters after the retries equal counters before the restart. |
| **Retry after crash** | Same, but with a simulated power loss (faulty file layer) instead of a clean stop. | Retries of requests whose records survived return the original decision. Requests whose records were lost in the last group-commit window are evaluated again. That is allowed by NFR-5 and the test counts them separately; they must all be from the final 5 ms before the crash. |

### 4.6 TS-07 Deadline, fallback and load shedding (FR-7 to FR-10, NFR-3)

**What it protects:** "never stuck". Payments must not wait longer than the time limit plus 1 ms.

**Two versions of each test:**

- **Logic version (every commit):** uses the simulated clock and fault hooks. Checks *what* answer comes back. Never flaky, because no real time is involved.
- **Timing version (nightly, and on the reference laptop):** uses the real clock and measures *when* the answer comes back. Timing tests on shared CI machines are noisy, so the strict NFR-3 bound is checked nightly and in benchmark runs ([09 Benchmark plan](09-benchmark-plan.md)), not on every commit (D-6).

| Test | Fault injected | Invariant |
|---|---|---|
| **Slow shard** | One shard sleeps 50 ms before replying (time limit 20 ms). | Decision is the fallback with reason `FALLBACK_TIMEOUT`. Small amounts `ALLOW`, large ones `REVIEW`, `ADD_PAYEE` `ALLOW` (FR-7, FR-8). |
| **Dead shard** | One shard thread dies with messages still queued (a live shard that accepted a message always replies). | Requests already waiting and new requests touching it all get `FALLBACK_OVERLOAD` at once. The caller never waits past the time limit. Waiting records are flushed with `shardSeq = -1` for the dead shard, then the engine restarts ([07](07-failure-modes.md) FM-SHD-1). |
| **Random slowness** | Each shard reply delayed by a random 0–40 ms. 5,000 requests. | Requests whose replies all arrived in time are normal decisions. All others are fallbacks. None is "missing". |
| **Queue full (FR-9)** | Shard queue capacity set to 4; flood it. | Immediate fallback with `FALLBACK_OVERLOAD`. In the timing version: answered in under 1 ms. The request never waits for queue space. |
| **Journal queue full** | Journal queue capacity set small and the writer stalled (fault hook on write/fsync). | Immediate `FALLBACK_OVERLOAD`, decided before any shard is contacted: counters are unchanged. No journal record for an event that changed counters is ever dropped. When the writer resumes, every accepted decision is in the journal ([design doc §11](03-design-doc.md#11-time-limit-fallback-and-load-shedding)). |
| **Config from rule set (FR-10)** | Publish a rule set with time limit 5 ms and threshold ₹500. | New requests use the new deadline and threshold. |
| **Fallback is journaled** | Any of the above. | The record exists and is marked fallback ([design doc §11](03-design-doc.md#11-time-limit-fallback-and-load-shedding)). |

> **Invariant TS-07-A (deadline, NFR-3).** In the timing version, for all but 1 in 10,000 requests: `responseSentTime − receiveTime ≤ timeLimit + 1 ms`, measured inside the server with `System.nanoTime()`. The run is at 5,000 req/s with random shard slowness.

If this ever fails, it is a real finding (for example a GC pause), not test noise. Record it in the benchmark plan's surprises section.

**Built (M9):** `DeadlineLoadTest` runs the real server and the simulator as two processes, with shards that stop at random. The time of each decision comes from the journal. On every build it runs for 4 seconds at 1,000 req/s with stops of up to 1 s, and allows 250 ms, because shared CI machines are slow. The strict version (`-Dprahari.deadline.seconds=60`) runs at 5,000 req/s with stops of up to 40 ms, skips the first 5 seconds, and allows 1 in 10,000 answers to be more than 1 ms late. Until M12 it allowed none and failed: 11 to 49 of 200,000 answers were later. M12 found the cause and changed both the code and the requirement ([09](09-benchmark-plan.md) §7.3).

### 4.7 TS-08 Journal and crash recovery (FR-38, FR-39, FR-44, NFR-5)

#### Part 1: record and file tests

| Test | Invariant |
|---|---|
| **Round trip** | Encode a random decision record, decode it: equal to the original. (Property test with random records.) |
| **Every field present (FR-38)** | A decoded record has the request, facts, `(shardId, shardSeq)` list, rule-set version, profile version, decision, reasons, shadow results and timing. |
| **Torn write at the end (FR-39)** | Write 1,000 records. Cut the last segment at **every byte offset** inside the last record (one test case per offset). The reader returns exactly the first 999 records and reports "truncated tail at offset X". |
| **Bit flip at the end** | Flip a random bit in the last record. The CRC check fails, the record is skipped, the reader reports a bad tail. |
| **Bit flip in the middle** | Flip a random bit in record 500 of 1,000. The reader reports **corruption** with the segment file name and offset. It never silently skips a middle record ([design doc §9](03-design-doc.md#9-the-journal)). What recovery does next is defined in [07 Failure modes](07-failure-modes.md). |
| **Zero-filled tail** | Append a run of zero bytes (as some file systems leave after a crash). Treated as a torn tail, not as records. |
| **Segment roll-over** | Records spanning several hourly segments are read back in order. |
| **Group commit timing** | With the simulated clock: fsync happens after 5 ms or 256 records, whichever comes first. |

#### Part 2: crash tests

There are two kinds of crash, and they lose different things:

| Crash kind | What survives | How we test it |
|---|---|---|
| **Process crash** (`kill -9`) | Everything already handed to the operating system, even if not fsynced yet. The OS still writes its file cache to disk. Only records still inside the Java process (in the writer's queue) are lost. | Kill the real server process. |
| **Power loss / OS crash** | Only what was fsynced. | The faulty file layer throws away all bytes after the last fsync. A real `kill -9` can't simulate this, which is why the faulty file layer exists. |

NFR-5 is written for the process crash. The power-loss test checks the same bound, since the group commit interval also limits unsynced data.

**Built so far (M6):** `JournalCrashTest` kills a small test process again and again on the same journal. Each new process recovers first and then decides on the recovered counters, so replaying the whole journal afterwards proves that every recovery was right. It runs on every build with 2 kills; `-Dprahari.crash.runs=40` for more. `ServerCrashTest` (M9) does the same to the real server process, over gRPC: one kill and restart on every build, more with `-Dprahari.crash.runs=20`. In both, every other process is killed right after its start. Until M20 none was, and that hid a real fault ([09](09-benchmark-plan.md) §7.3).

The list below is the original plan. `ServerCrashTest` differs in two points. A run lasts 0.5 to 1.5 s, because more kills find more than longer runs. And there is no flag that dumps counters: each start continues with the counters it recovered, so if the whole journal replays exactly afterwards, every recovery was right.

**Process crash test (nightly, tag `crash`):**

1. Start Postgres (Testcontainers) and the real `prahari-server` as a **separate process**.
2. Run the simulator's open-model sender at 2,000 req/s. The sender logs every response it receives: `requestId`, response time, decision.
3. After a random time (5–60 s), kill the server with `ProcessHandle.destroyForcibly()`. (On Linux and macOS this is `kill -9`; on Windows it is the equivalent forced termination.) Note the kill time `K`.
4. Start the server again with the flag `--dump-counters-after-recovery <file>`, which writes all recovered counter values to a file once recovery finishes (D-7).
5. Check the invariants below.
6. Repeat 20 times per nightly run with different seeds.

> **Invariant TS-08-A (bounded loss, NFR-5).** Every request whose response the sender received before `K − 10 ms` is in the journal. (10 ms = the 5 ms group-commit interval plus 5 ms tolerance for timing between the sender and the killed process, D-8.) Requests answered in the last 10 ms, or still in flight at `K`, may or may not be present.

> **Invariant TS-08-B (correct rebuild, FR-44).** Feed the reference counter with every request that (a) the sender saw a response for and (b) is present in the journal. Its counter values equal the dumped recovered values for every key and window.

> **Invariant TS-08-C (idempotency survives, FR-13).** Re-sending any request from the last 10 minutes that is in the journal returns its original decision.

In plain words: "after a crash, counters equal what they should be, minus at most the last few milliseconds of decisions", which is exactly the success metric in the [PRD](01-product-requirements.md#7-how-well-know-it-worked-success-metrics).

**Power-loss test (every commit, in-process, fast):** the same three invariants, using the faulty file layer and the simulated clock instead of a real process kill. Because time is simulated, the bound is exact: only records not yet fsynced may be missing. This version is deterministic, so it also runs inside the simulation harness (§5).

### 4.8 TS-09 Queue implementations

**What it protects:** the hand-written bounded MPSC ring buffer ([design doc §5](03-design-doc.md#5-threading-model)). The design doc lists a subtle bug in it as a top risk (§17). This suite decides whether it can become the default.

**The same test runs against all three queues:** `ArrayBlockingQueue`, JCTools `MpscArrayQueue`, and ours. JCTools is the **control**: it is widely used and trusted, so if a test fails on JCTools too, the test is wrong, not the queue.

**The stress test:**

1. `P` producer threads (1, 2, 4, 16, 64). Each sends the messages `(producerId, 0)`, `(producerId, 1)`, `(producerId, 2)`, … as fast as it can.
2. One consumer thread takes messages out.
3. Small capacities (2, 4, 1,024) so the queue fills, empties and wraps around constantly. Index maths uses `index & (capacity − 1)`, which only works for powers of two, so every queue **rejects** a non-power-of-two capacity such as 3 at construction (unit test) instead of quietly misbehaving.
4. When `offer` returns "full", the producer retries. It must never block inside the queue.

> **Invariant TS-09-A.** For every producer, the consumer sees `0, 1, 2, …, N−1` **in order, each exactly once**. No message lost, none duplicated, per-producer order kept.

> **Invariant TS-09-B.** `offer` on a full queue returns "full" immediately. `poll` on an empty queue returns "empty" immediately. Neither ever blocks.

> **Invariant TS-09-C.** Sizes reported by the queue are never negative and never above capacity.

**Duration:** 10 seconds per configuration per commit. 10 minutes per configuration nightly.

**Extra tips:**
- Run the nightly stress test on an ARM machine too, if one is available (for example an Apple Silicon laptop). ARM CPUs reorder memory operations more freely than x86, so a missing memory barrier that never fails on x86 can fail there.
- Optionally use **jcstress**, the OpenJDK tool built for testing concurrent code, for the few lines that publish a slot. It runs tiny tests billions of times in many interleavings.

**Decision rule** (from design doc §17): if ours passes everything and benchmarks faster, it becomes the default. If there is any doubt, JCTools ships as the default and ours stays a benchmarked experiment.

### 4.9 TS-10 Hot-path allocation (NFR-7)

**What it protects:** "the shard's counter update and read path allocates no objects". No allocation means nothing for the garbage collector to clean up, so no GC pauses caused by the hot path.

**What counts as the hot path** (D-9): a shard handling a read-then-add message for a key that already exists, or inserting a key into a pre-sized map below its resize point. These are allowed to allocate, because they are rare and can't be pre-allocated: growing the map, growing a distinct counter's payer set, and the background eviction sweep.

**How the test works:**

1. Start a shard in a test JVM with fixed flags. Pre-create 100,000 keys.
2. **Warm up:** send 200,000 messages, so the JIT compiler has compiled the hot code (see [benchmark plan §1](09-benchmark-plan.md) for why Java needs warm-up).
3. Read the shard thread's allocated-bytes counter with `com.sun.management.ThreadMXBean.getThreadAllocatedBytes(threadId)`. This is an exact per-thread count kept by the JVM.
4. Send 1,000,000 messages for existing keys.
5. Read the counter again.

> **Invariant TS-10-A.** The shard thread's allocated bytes did not change during step 4: the difference is **0**.

**Finding the culprit with JFR.** The same test also runs a JFR recording, using the `jdk.jfr.consumer.RecordingStream` API, listening to allocation events (`jdk.ObjectAllocationSample`) on threads named `prahari-shard-*`. When TS-10-A fails, the test prints the stack traces JFR captured, so you see *which line* allocated. ThreadMXBean is the exact pass/fail gate. JFR samples allocations, so it can miss small ones, but it tells you where they are (D-9).

**Common causes to expect:** boxing a `long` into a `Long`, a lambda that captures a variable, an iterator over a collection, string building in a log line, varargs calls.

### 4.10 TS-17 V2 suites

They are written together with the feature they test, and follow the same patterns as V1. 17g belongs to a feature that is not part of V2 ([plan](13-implementation-plan.md) §2).

| Suite | What it checks | Invariant |
|---|---|---|
| **17a Rollout stability (FR-36)** | `hash(ruleId, userId) mod 100 < rolloutPercent`. Built: `RolloutTest`, `DecisionStepsTest`, `RuleApiTest`, `RuleSetApiTest`, and partial rollouts in every simulated run | (1) A user who is in at 10% is still in at 20%, 50% and 100%. (2) For 100,000 random users, the share that is in is within ±1 percentage point of `rolloutPercent`. (3) Two rules with the same percent pick different user sets (the hash includes `ruleId`). (4) Users outside the rollout get the rule as shadow. (5) A replay of the journal, with the rule sets read back from Postgres, gives the same answers across a rollout from 10% to 50% and back. |
| **17b Snapshot recovery equivalence (FR-45, NFR-9)** | Recovery from snapshot + journal tail. Built: `RecoveryTest`, `SimulationTest`, `ThreadedRun`, `ServerCrashTest` | For random snapshot points, including snapshots taken while events arrive: counters after "latest snapshot + replay after its `shardSeq`" equal the counters after a full replay, exactly. A damaged snapshot, and one that knows events the journal lost in a crash, is left out, and recovery falls back to an older one or to a full replay. |
| **17c Late events (FR-55)** | Outcome events with old event times. Built: `CounterTablePropertiesTest`, `OutcomeFeedTest` | Property test with the TS-02 reference counter and events up to 30 hours late: a late event goes into the bucket for its event time if still inside the window; otherwise it is dropped and the drop metric goes up by one. The reference and real counter agree exactly. |
| **17d Kafka outcomes, exactly-once effect (FR-52 to FR-54)** | Kafka delivers "at least once": after a restart, some outcomes arrive again. Built: `OutcomeCrashTest` and `OutcomeFeedTest` with a real Kafka (Testcontainers), and an outcome feed in every run of `SimulationTest` and `DeterminismTest` | Each outcome changes counters **exactly once**. `OutcomeCrashTest` kills server processes while they read the feed, then compares the counters of every user with the outcomes that were sent. The simulated runs check more places: the journal has every outcome of the feed exactly once and without a hole, over crashes that lose the end of the journal, dying shards and full queues; a replay gives the same counters. `FRAUD_CONFIRMED` puts device and payee on the blocklist, also after a restart, and an entry that an admin removed does not come back. |
| **17e Hot keys (FR-56, FR-57)** | Top-K detection and split counters. Built: `HotKeysTest`, `SplitPayeesTest`, `HotKeyApiTest`, and split payees in every run of `SimulationTest` and `DeterminismTest` | A key with more than 1/64 of the sampled messages is always found, and no share is reported too high. After a merge, every part of a split payee has the count and sum of the unsplit one, and nothing is merged twice or lost when a queue is full. Replay gives the same counters for every part, over restarts that split and unsplit payees. |
| **17f Backfill (FR-37)** | Filling a new counter from history. Built: `CounterBackfillTest`, `BackfillApiTest`, and backfills in the runs of `SimulationTest`, `DeterminismTest` and `ThreadedRun` | After a backfill, the new counter equals one that was kept all along, for every key. A second backfill finds nothing missing, also after a crash in the middle of the first. Replay and recovery give the same counters over a backfill. A rule can't go `LIVE` until its backfill is complete or explicitly skipped. |
| **17g LLM eval set (FR-58 to FR-60)** | 50+ prompts with expected rules | Reports two numbers: **compile-pass rate** (generated rule compiles) and **match rate**. A generated rule "matches" when, on a fixed recorded journal, it matches exactly the same set of requests as the expected rule (same behaviour, even if written differently) (D-11). Also checks a generated rule is always `DRAFT` and can never go straight to `LIVE`. Runs manually or nightly, never per commit: it costs money and LLM output varies. |

### 4.11 The remaining suites

| ID | Suite | What it covers |
|---|---|---|
| **TS-12** | **Integration (Postgres)** | Flyway migrations apply on an empty database. Rule create/edit creates versions (FR-32). Publish compiles everything or changes nothing (FR-33). Rollback re-publishes an old version (FR-35). Profiles load at startup and on reload (FR-22). Modes: only `SHADOW` and `LIVE` run (FR-31). A back-test job over a recorded journal reports per-rule matches, and with a label file, frauds caught and honest requests affected (FR-42). Uses Testcontainers so it runs against a real Postgres, from the same image as in Docker Compose. That matters: another build of the same version accepted a time zone name that this one refuses. The tests start the whole server on a free port and talk to it over HTTP (`RuleApiTest`, `RuleSetApiTest`, `ProfileReloadTest`, `LifecycleTest`, `BacktestApiTest`). |
| **TS-13** | **API contract** | Every gRPC field and every REST endpoint in the [API spec](05-api-spec.md): status codes, JSON shapes, error bodies. Missing or wrong API key → `401` (FR-47): `SecurityTest` asks Spring for its list of routes, so a new endpoint is tested without anybody remembering to add it. The decision response carries decision ID, rule-set version, profile version and reasons (FR-1, FR-2, FR-4, FR-24). The `.proto` file has no breaking changes against the last release. The request message has no label field (FR-49). `ContractTest` compares the `.proto` file with a stored list of its fields and numbers, and with the copy in the API spec. `DecisionApiTest` checks answers and errors through a real gRPC connection. |
| **TS-14** | **End-to-end with the simulator** | `docker compose up` (Postgres), start the server, load generated profiles, publish the standard fraud rules, run the simulator at 1,000 req/s for 2 minutes (commit) or 30 minutes (nightly). Checks: every request answered; label file row count = requests sent; no label value appears anywhere in the journal; a back-test over the run produces the per-rule detection report; the `/actuator/prometheus` endpoint exposes the metrics listed in NFR-10. **Built (M9):** `EndToEndTest`, 8 seconds at 300 req/s on every build, longer with `-Dprahari.e2e.seconds=120`. It also replays the whole journal. The back-test over a run is tested without a server: `SimulatorRunTest` back-tests the rules that were live and expects the run's own numbers. `MetricsTest` checks the metrics: it compares the running server with the tables of [11 §3](11-observability.md), checks the numbers after a few known requests, and sends 10,000 different users to see that no series and no log line is added. `LoggingTest` checks that every line is JSON and that a flood of problems is logged once. |
| **TS-15** | **Memory and recovery time** | Memory (NFR-6): 200,000 active users, the standard rule set, a simulated 24 hours in fast-forward mode; heap used after a full GC stays under 2 GB. Eviction (FR-20): after 26 more simulated hours with half the users idle, their keys are gone. Recovery time (NFR-8): restart on a 24-hour journal of 5 million decisions; recovery finishes in under 60 s. The timing parts run nightly on the reference laptop and are reported in the [benchmark plan](09-benchmark-plan.md). |
| **TS-16** | **Simulator** | Same seed → the same requests and decisions and a byte-identical label file (FR-51). Each of the four fraud scenarios appears at its configured share (FR-48). Profile history is produced for every user and payee and is consistent with live behaviour (FR-50). Labels go only to the label file (FR-49). Details in the [simulator spec](10-simulator-spec.md). |

---

## 5. The seeded simulation harness (TS-11)

### 5.1 The idea

The technique is called **deterministic simulation testing**: seeded, reproducible runs with injected faults. A full-scale version runs the whole system inside one process with fake time, fake disks and fake networks, all driven by one random seed. It injects faults on purpose, checks invariants after every run, and runs millions of seeds. When a seed fails, re-running that seed replays the exact same failure.

Prahari uses a **scaled-down** version of the same idea. Everything runs in one process. No real network or real disk timing is involved.

### 5.2 What one simulation run does

```
seed ──► random choices ──► run ──► check all invariants ──► pass / FAIL(seed)
```

1. **Pick everything from the seed:** shard count, rule sets, traffic (a few thousand requests from a small population), and a **fault plan**.
2. **Run the engine** with the simulated clock and the faulty file layer.
3. **Apply faults** as the run goes, chosen by the seed:

| Fault | What it does |
|---|---|
| Slow shard reply | Delays a shard's reply past the deadline. |
| Shard death | A shard thread dies. Waiting records are flushed with `shardSeq = -1` for it, then the engine is discarded and a new one runs recovery (as in [07](07-failure-modes.md) FM-SHD-1). |
| Journal stall | The journal writer stops writing for a while, so its queue fills and requests get the overload fallback. |
| Full queue | Temporarily shrinks a shard queue. |
| Crash point | At a random step, "power loss": unsynced journal bytes are thrown away, the engine is discarded, a new one runs recovery from the journal. |
| Disk trouble | The disk is full, or syncs fail, for a while. The writer must keep the records and write them again. |
| Journal truncation | Cuts the last segment at a random byte before recovery. |
| Shard-count change | Restarts with another number of shards. |
| Duplicate request | Re-sends an earlier `requestId`, sometimes concurrently, sometimes after a crash. |
| Rule-set publish | Publishes a new tagged rule set (TS-05 style) mid-run. |
| Profile reload | Swaps profiles mid-run. |

4. **Check every invariant** at the end of the run (and after every crash):

| Invariant | From |
|---|---|
| Facts replay = live | TS-04-A |
| Recompute = live | TS-04-B |
| No decision mixes rule sets or profile versions | TS-05-A |
| Each `requestId` evaluated once (except records lost to a crash's unsynced tail) | TS-06 |
| No journaled decision lost except the unsynced tail at each crash | TS-08-A |
| Recovered counters = reference counter | TS-08-B |
| Every request got an answer. (Deadlines use the real clock, so whether an answer is on *time* is checked by TS-07 itself, not here. Here the seed decides when a time limit runs out.) | TS-07 |
| Fallback answers follow FR-8 exactly | TS-01 |

### 5.3 Two modes: fully deterministic vs real threads

Real threads are scheduled by the operating system, which no seed can control. So the harness has two modes (D-12):

| Mode | How it runs | Same seed = same run? | What it's good at |
|---|---|---|---|
| **`DETERMINISTIC`** | One scheduler thread drives everything. Shard loops expose a "handle one message" step, and the decision pipeline is split into steps (stamp → scatter → gather → decide). The scheduler picks, using the seed, which shard or request moves next. | **Yes, exactly.** | Logic bugs in ordering, recovery, swaps and idempotency. Every failure reproduces 100% of the time. |
| **`REAL_THREADS`** | Same seeded inputs and fault plan, but real shard threads and real request threads. | Inputs yes, thread timing no. | Real memory-visibility and race bugs that a single-threaded scheduler can never show. A failing seed may need several re-runs to fail again. |

The deterministic mode needs a few small things from the core: shards and the journal writer expose a single-step method, and the decision pipeline is callable step by step, down to "check for a repeat" and "send the message for one more shard". Production uses the same code, called from the normal threads. This is a design-for-testing choice, not a separate code path.

### 5.4 When a seed fails

The harness prints everything needed to repeat it:

```
SIMULATION FAILED
  seed:   0x5EED2C419A07
  mode:   DETERMINISTIC
  step:   8,442
  detail: TS-04-B recompute = live: [decision 1766003266475156 (r341): count(user, 1m, PAYMENT) was 1 live, recompute gives 0]
  last 50 events written to: build/sim-failures/0x5EED2C419A07.trace
Re-run with:
  ./gradlew :prahari-core:simulate --args="--seed 0x5EED2C419A07 --mode DETERMINISTIC --requests 1000"
```

**The workflow for a found bug:**

1. Re-run the seed. In `DETERMINISTIC` mode it fails the same way every time.
2. Debug it with breakpoints. Because the run is repeatable, you can stop at step 18,441 and look around.
3. Fix the bug.
4. **Keep the seed.** Add it to `prahari-core/src/test/resources/sim/regression-seeds.txt` with a one-line comment:
   ```
   # 2027-02-03  late shard reply skipped shardSeq in record (fixed in a1b2c3d)
   0x5EED2C419A07 DETERMINISTIC 1000
   ```
   A JUnit test runs every seed in this file on every commit, so the bug can never come back silently.
5. **Also write a small, direct test** at the lowest layer that shows the bug (for example a unit test for the journal writer). Why both? If the traffic generator changes later, the same seed produces different traffic and may no longer hit the bug. The small direct test doesn't depend on the generator.

### 5.5 How much to run

| When | Seeds | Mode |
|---|---|---|
| Every commit | 100 new random seeds + every regression seed | `DETERMINISTIC` |
| Nightly | 10,000 seeds | `DETERMINISTIC` |
| Nightly | 1,000 seeds | `REAL_THREADS` |
| Before a release / milestone | As many as fit in a night | Both |

The nightly job prints the seed range it used, so a failure from last night can be repeated today. By hand: `./gradlew :prahari-core:simulate --args="--seeds 10000"`, with `--mode REAL_THREADS` for the other mode. There is no nightly job yet.

**Result (M6, 2026-12-27):** the eighth random seed found a real bug (see `regression-seeds.txt`). After the fix, 3,000 `DETERMINISTIC` and 400 `REAL_THREADS` seeds of 1,000 requests each passed.

**Do the tests notice a broken replay?** Nine deliberate mistakes were built in, one at a time: events applied in the wrong order, answers not restored, part of a counter lost when keys move to another shard, and so on. The existing tests caught seven. For the other two (the distinct-set size after a move, and decision IDs that ran ahead of the clock) direct tests were added: `CounterTableCopyTest` and a case in `RecoveryTest`.

---

## 6. Requirement traceability

Every requirement maps to at least one test suite. "BP" means the [benchmark plan](09-benchmark-plan.md); "CI" means a build check (§7).

### Functional requirements

| Req | Short name | Covered by |
|---|---|---|
| FR-1 | Decision for a checkpoint | TS-13, TS-14 |
| FR-2 | Reason codes | TS-01, TS-13 |
| FR-3 | Strictest action wins | TS-01 |
| FR-4 | Rule-set version and decision ID | TS-13, TS-05 |
| FR-5 | Exactly one rule set per decision | TS-05, TS-11 |
| FR-6 | Shadow rules never change the decision | TS-01, TS-04, TS-13 |
| FR-7 | Time limit → fallback | TS-07, TS-11 |
| FR-8 | Fallback values | TS-01, TS-07, TS-11 |
| FR-9 | Load shedding on full queue | TS-07, BP |
| FR-10 | Fallback config in rule set | TS-05, TS-07 |
| FR-11 | Repeat `requestId` → same decision | TS-06, TS-11 |
| FR-12 | Concurrent duplicates → one evaluation | TS-06 |
| FR-13 | Idempotency after restart | TS-06, TS-08 |
| FR-14 | Counters by entity and pair | TS-01, TS-02 |
| FR-15 | Count, sum, distinct | TS-02 |
| FR-16 | Windows and 12 buckets | TS-02 |
| FR-17 | Values before the request | TS-01, TS-02 |
| FR-18 | Attempts counted | TS-01 |
| FR-19 | Only needed counters | TS-01, TS-03 |
| FR-20 | Idle key eviction | TS-02, TS-15 |
| FR-21 | Distinct cap and saturated | TS-02 |
| FR-22 | Profile load and reload | TS-12 |
| FR-23 | Atomic profile swap | TS-05, TS-11 |
| FR-24 | Profile version recorded | TS-13, TS-05 |
| FR-25 | Missing profile defaults | TS-01, TS-03 |
| FR-26 | Rule language | TS-03 |
| FR-27 | Clear errors with line and column | TS-03 |
| FR-28 | Type errors rejected | TS-03 |
| FR-29 | Feature list per rule | TS-03 |
| FR-30 | No side effects, no arbitrary code | TS-03 |
| FR-31 | Rule modes | TS-12, TS-13 |
| FR-32 | Rule versions kept | TS-12, TS-13 |
| FR-33 | Publish all-or-nothing | TS-12, TS-13 |
| FR-34 | Publish takes effect immediately | TS-05, TS-12 |
| FR-35 | Rollback | TS-12, TS-13 |
| FR-36 | V2 rollout | TS-17a |
| FR-37 | V2 backfill | TS-17f |
| FR-38 | Journal record contents | TS-08, TS-12 |
| FR-39 | Checksums, torn writes | TS-08, TS-11 |
| FR-40 | Facts replay = live | TS-04, TS-11 |
| FR-41 | Recompute = live | TS-04, TS-11 |
| FR-42 | Back-test report | TS-12, TS-14, `BacktestTest`, `BacktestVersusLiveTest` |
| FR-43 | Back-test doesn't slow live | BP (experiment 10), `BacktestLoadTest` |
| FR-44 | Rebuild counters on startup | TS-08, TS-11, TS-15 |
| FR-45 | V2 snapshots | TS-17b |
| FR-46 | Admin REST endpoints | TS-13 |
| FR-47 | Admin API key | TS-13 |
| FR-48 | Simulator traffic and scenarios | TS-16, TS-14 |
| FR-49 | Labels never sent | TS-16, TS-13, TS-14 |
| FR-50 | Profile history | TS-16, TS-12 |
| FR-51 | Reproducible from a seed | TS-16 |
| FR-52 | V2 Kafka outcomes | TS-17d |
| FR-53 | V2 outcome counters | TS-17d |
| FR-54 | V2 blocklists | TS-17d |
| FR-55 | V2 late events | TS-17c |
| FR-56 | V2 hot-key detection | TS-17e |
| FR-57 | V2 hot-key split | TS-17e |
| FR-58 | V2 LLM drafts | TS-17g |
| FR-59 | V2 LLM rules never straight to live | TS-17g, TS-13 |
| FR-60 | V2 eval set | TS-17g |

### Non-functional requirements

| Req | Short name | Covered by |
|---|---|---|
| NFR-1 | End-to-end p99 | BP (macro-benchmarks) |
| NFR-2 | Engine-only p99 | BP (macro-benchmarks) |
| NFR-3 | At most 1 in 10,000 responses after limit + 1 ms | TS-07 (timing version), BP |
| NFR-4 | Determinism 100% | TS-04, TS-11 |
| NFR-5 | Durability bound | TS-08 |
| NFR-6 | Heap under 2 GB | TS-15 |
| NFR-7 | Allocation-free hot path | TS-10, BP (JMH `-prof gc`) |
| NFR-8 | Recovery under 60 s | TS-15, BP (experiment 9) |
| NFR-9 | V2 snapshot recovery 5x faster | TS-17b, BP (experiment 9) |
| NFR-10 | Metrics exposed | TS-14 (scrape check) |
| NFR-11 | Security | TS-03 (safety), TS-13 (API key), CI (secret scan) |
| NFR-12 | Reproducible benchmarks | BP, CI (results folder check) |
| NFR-13 | Core has no web framework; coverage ≥ 80% | CI (dependency check, coverage gate) |
| NFR-14 | Portability | CI (OS matrix), manual Docker check |

---

## 7. Continuous integration (CI)

**CI** means a server builds and tests the code automatically on every push (for example GitHub Actions). The goal: every commit is checked fast, and slow, deep checks run every night.

### 7.1 On every commit (target: under 10 minutes)

| Step | What |
|---|---|
| Build | Compile all modules with Java 25. |
| Unit + property | `./gradlew test` (tag `fast`), jqwik at 1,000 tries. |
| Golden + contract | Rule golden files, API contract tests, proto breaking-change check. |
| Integration | Testcontainers Postgres. |
| Determinism (short) | 200 seeds. |
| Simulation (short) | 100 new seeds + all regression seeds, `DETERMINISTIC`. |
| Hot swap (short) | 30 seconds. |
| Queue stress (short) | 10 seconds per configuration. |
| Power-loss crash test | In-process, simulated clock. |
| Allocation | TS-10. |
| End-to-end (short) | 2 minutes at 1,000 req/s. |
| Coverage gate | JaCoCo line coverage of `prahari-core` ≥ 80% or the build fails (NFR-13). |
| Dependency check | Build fails if `prahari-core` depends on Spring or any web framework (NFR-13). |
| Secret scan | A secret scanner (for example gitleaks) fails the build on committed keys (NFR-11). |
| OS matrix | All of the above on Linux, Windows and macOS (NFR-14, D-14). |
| Results folder check | Every folder under `prahari-bench/results/` has `env.txt` and `reproduce.sh` (NFR-12). |

### 7.2 Nightly

**Not automated yet.** There is no nightly job; these are the long versions of the tests, started by hand with the system properties named in this document. The strict timing test and the memory and recovery measurements run on the reference laptop.

| Step | What |
|---|---|
| Property tests (deep) | jqwik at 100,000 tries. |
| Determinism (long) | 5,000 seeds, 20,000 requests each. |
| Simulation (long) | 10,000 `DETERMINISTIC` + 1,000 `REAL_THREADS` seeds. Seed range printed. |
| Process crash tests | 20 kill-and-recover cycles (tag `crash`). |
| Hot swap (long) | 10 minutes. |
| Queue stress (long) | 10 minutes per configuration, plus ARM if available. |
| Deadline timing | TS-07 timing version, 10 minutes at 5,000 req/s. |
| Memory and recovery time | TS-15. |
| End-to-end (long) | 30 minutes with the detection report. |
| V2 (once V2 starts) | TS-17 suites; Kafka via Testcontainers. LLM eval set manually or weekly. |

A nightly failure is treated like a broken build: fix it, or reproduce it with its seed and add the seed to the regression file, before new feature work.

### 7.3 Coverage, honestly

NFR-13 asks for 80% line coverage of `prahari-core`. Coverage tells you what code *ran* during tests, not whether the tests *checked* the right thing. The invariants in this document are the real quality bar. Coverage is a safety net that points at code no test touches at all.

---

## Decisions made in this document

These fill gaps in the requirements or design doc. Each is the smallest sensible choice. If one turns out wrong, change it here and add an ADR if it affects the design.

| ID | Decision | Why |
|---|---|---|
| D-1 | Counter tests compare with a reference that **uses the same bucket rule**, and require **exact** equality. A separate property checks the bounded error against an exact sliding window. | Exact equality finds edge bugs that a tolerance would hide. |
| D-2 | Bucket rule details: buckets line up with multiples of the bucket size from the Unix epoch. A read is taken "as of" `max(head, event timestamp)`, so a request sees every event its shard applied before it. | The design doc says windows are read "as of time t" and that A sees B if B reached the shard first (§7, §8). This writes down one precise rule both can agree on. |
| D-3 | Idle keys are evicted after **26 h** of event-time inactivity (24 h + one bucket of the 24-hour window), not exactly 24 h. FR-20 now states this. | Exactly 24 h can change reads when an event arrives slightly out of order at a bucket edge. The margin makes eviction invisible (TS-02-C). |
| D-4 | Facts replay of a **fallback** record checks the fallback logic (amount vs recorded threshold), not rule evaluation. | Rules were never evaluated for that request, so there is nothing else to replay. |
| D-5 | A record is written only after every accepted shard message has replied, however late (design doc §11). `shardSeq = -1` appears only when a shard thread died; recompute must **flag** such a record, never silently replay it wrong ([07 Failure modes](07-failure-modes.md) FM-SHD-1). | Late replies are normal under the time limit; a dead shard is the only way a reply can be missing. |
| D-6 | The strict NFR-3 timing check runs **nightly and on the reference laptop**, not on every commit. Every commit runs the logic version with a simulated clock. | Shared CI machines have noisy timing. A flaky test gets ignored, which is worse than no test. |
| D-7 | The crash test checks recovered counters by replaying the journal of all runs, not by reading them out of the server. (Changed in M9; the plan was a startup flag that dumps them to a file.) | A decision made after a restart shows the counters it saw. No test-only code in the server. |
| D-8 | Crash-test tolerance: every request answered more than **10 ms** (5 ms group commit + 5 ms timing slack) before the kill must be in the journal. | The test harness and the server don't share a perfectly synchronised clock or kill moment. |
| D-9 | The NFR-7 "hot path" means read-then-add for existing keys and inserts below the map's resize point. Map growth, distinct-set growth and the eviction sweep may allocate. The pass/fail gate is the exact per-thread allocated-bytes counter; JFR is used to find the cause. | Growth can't be pre-allocated for a 10,000-value cap. JFR samples allocations, so alone it could miss small ones. |
| D-10 | V2 Kafka outcomes: each `OUTCOME` journal record stores its Kafka partition and offset. After a restart, the feed goes on behind the last journaled offset. | Kafka delivers at least once. This turns that into "counted exactly once". The [journal format](06-data-and-storage.md) has the field (§3.7). |
| D-11 | LLM eval "match" means the generated rule matches exactly the same requests as the expected rule on a fixed recorded journal. | Two rules can be written differently and mean the same thing. Behaviour is what matters. |
| D-12 | The simulation harness has two modes: `DETERMINISTIC` (one scheduler thread, fully reproducible) and `REAL_THREADS` (seeded inputs, real threads). The core exposes a single-step shard method and a step-by-step decision pipeline so the deterministic mode can drive it. | Real thread timing can't be controlled by a seed. This keeps one code path while making most failures reproduce exactly. |
| D-13 | Fault injection uses a hooks interface passed in at construction, with a do-nothing production implementation. | No test-only branches in production code. |
| D-14 | Every push builds and tests on Linux, Windows and macOS. *Changed in M12, before: Windows and macOS nightly and without the database tests.* | Hosted Windows and macOS machines cannot run Linux containers, so they start a Postgres of their own. Only the test that freezes the database container needs Docker. |
