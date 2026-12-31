# 09 · Benchmark plan

> **What is this document?**
> How we measure Prahari's speed honestly: the rules every measurement follows, the small and large benchmarks, the comparison experiments, how to read profiler output, and where results get written down.
> Often called a **benchmark plan**, **performance test plan** or **load-test plan**. Teams that run services also keep a **capacity plan** built from the same numbers. The "results log" at the end is like a lab notebook: every number, with how it was produced.

| | |
|---|---|
| **Status** | Draft v1 |
| **Owner** | Aira Jena |
| **Last updated** | 2026-12-24 |
| **Related** | [02 Requirements spec](02-requirements-spec.md) (NFR-1 to NFR-3, NFR-7 to NFR-9, NFR-12), [03 Design doc](03-design-doc.md), [08 Test plan](08-test-plan.md), [10 Simulator spec](10-simulator-spec.md) |

---

## 1. Principles: how to measure without fooling yourself

Performance numbers are easy to get wrong and easy to inflate by accident. Interviewers who know performance will ask *how* a number was measured before they care what it is. These rules are what make Prahari's numbers believable.

### 1.1 No coordinated omission

**The mistake.** Most simple load tools work like this: send a request, wait for the answer, send the next one. This is a **closed model**. When the system stalls, the tool *also* stops sending, because it's waiting. So the stall affects only one measured request, and the slow period almost disappears from the results. The tool and the system "coordinate" to omit the bad data. That's **coordinated omission** (see [glossary](glossary.md)).

**A simple example.** We want 1,000 requests per second for 10 seconds: one request every 1 ms, 10,000 requests in total. Normally each takes 1 ms. Then the system freezes for 200 ms once.

| | Naive closed-loop tool | Honest open-model tool |
|---|---|---|
| During the freeze | Sends 1 request, waits 200 ms for it | Keeps sending on schedule: 200 requests should have gone out during the freeze |
| Slow samples recorded | 1 sample of 200 ms | ~200 samples: 200 ms, 199 ms, 198 ms … 1 ms (each timed from when it *should* have been sent) |
| Reported p99 | ~1 ms (one bad sample in 10,000 doesn't reach the top 1%) | ~100 ms (the worst 100 samples are all between 101 and 200 ms) |
| Truth for real users | 200 users waited during the freeze | Matches the truth |

Real payment traffic is an **open model**: users don't politely wait for Prahari to recover before paying. So we measure the same way.

**What we do:**
1. **Fixed intended rate.** The load generator decides in advance when each request *should* be sent: request `i` at `start + i × (1 / rate)`.
2. **Never wait to send.** Requests are sent asynchronously (non-blocking gRPC calls, or new virtual threads in engine-only mode). A slow answer never delays the next send.
3. **Time from the intended send time.** Latency = `response time − intended send time`, not `− actual send time`. If the sender itself fell behind, that delay counts against the result. That's conservative: it can only make our numbers worse, never better.
4. **Check the sender.** We also record **sender lag** = actual send time − intended send time. If sender lag p99.9 is above 1 ms, the load generator was the bottleneck. The run is marked invalid (too pessimistic). Result tables mark such rows with a star: the real latency is at most the number shown.
5. **Stop a run that cannot be finished.** This sender never slows down, so an engine that cannot keep up would fill the memory with waiting requests. When a full second of requests is waiting, the run ends and is reported as *overloaded*, without latencies.

The open-model sender is shared by this harness and the [simulator](10-simulator-spec.md#94-the-open-model-sender).

### 1.2 Percentiles, not averages

An average hides the slow requests that users actually notice. Example: 99 requests take 1 ms and 1 takes 500 ms. The average is about 6 ms. No request took 6 ms. The p99 tells you the real story.

We always report **p50, p99, p99.9 and max**, recorded with **HdrHistogram** (a library that records every latency into buckets precise to about 3 significant digits, including the rare slow ones). We save the raw histogram files too (`.hlog`), so percentiles can be re-computed or plotted later.

Two more rules:
- **Report the fallback rate next to latency.** A system that answers "fallback" to half its requests looks very fast. Every result row shows the percentage of `FALLBACK_TIMEOUT` and `FALLBACK_OVERLOAD` answers.
- **Never average percentiles across runs.** The average of five p99s is not a p99. We report the median of the five runs' p99s, plus the min and max (§1.4).

### 1.3 Warm-up, and why Java needs it

Java doesn't start at full speed. When a program starts:

1. The JVM **interprets** bytecode, which is slow.
2. It counts how often each method runs. Hot methods are compiled to machine code by a quick compiler (**C1**).
3. Very hot methods are compiled again by an optimising compiler (**C2**). C2 uses what it has seen so far (which types appear, which branches are taken) to make very fast code.
4. If behaviour changes later, the JVM can throw compiled code away and compile again.

On top of that, classes load on first use, CPU caches and the OS page cache are cold, and the heap hasn't settled into a steady pattern yet. So the first seconds of any run are slow for reasons that have nothing to do with steady-state performance.

**What we do:**
- **JMH** handles warm-up for micro-benchmarks (§2).
- **Macro-benchmarks** run at the target rate for **8 seconds of warm-up** that are thrown away, then measure for **12 seconds**. The first plan was 60 and 120 seconds. The "latency over time" chart shows that p99 per second is steady after about 2 seconds. Longer runs would have shown the same and cost a day (D-6).
- Since 2026-12-30 the rate **grows during the first half of the warm-up**. Before, a cold server that got 10,000 requests per second at once fell a second behind in its third second and never got to show that it can keep up with them.
- Engine runs start with **a full day of counters** (`--recover-from`), not with empty tables, because empty tables are small and fast.
- Fix the heap size (`-Xms` = `-Xmx`) and use `-XX:+AlwaysPreTouch` so the JVM touches all heap memory at startup instead of paying page faults during measurement.
- We report warm-up separately once (a "latency over time" chart that includes it), because a cold start *is* interesting for crash recovery, it just isn't steady state.

### 1.4 Multiple runs and variance

One run is an anecdote. The headline numbers come from **5 runs**, comparisons from at least **3**, each in a fresh JVM. We report the median, and the spread (min to max) of each percentile. Configurations take turns (A, B, A, B), so that a warm laptop hits all of them alike.

If the spread of p99 across runs is more than 20% of the median, something is noisy. Find it before trusting the number. Common causes on a laptop:
- **Thermal throttling:** the CPU slows down when hot. Keep the laptop plugged in, on a hard surface, with the "best performance" power mode.
- **Other programs:** browsers, IDE indexing, antivirus scans, a build in another window. `QuietRun` watches them: a run starts only when all other programs together use less than 1.5 processors, and a run that they disturbed is thrown away and repeated.
- **The load generator on the same machine** competes with the shards for CPU ([design doc §17](03-design-doc.md#17-risks-and-open-questions)). Use a second machine when possible, and always record which setup was used.

### 1.5 Record everything, script everything

Every number must be reproducible by someone else (NFR-12). Each result folder contains:

| File | Contents |
|---|---|
| `env.txt` | CPU, cores, memory, disk, OS, JDK with its exact version, JVM flags, power mode, commit hash and whether code had uncommitted changes, date, and that the load generator ran on the same machine. |
| `reproduce.sh` | One command that repeats exactly this experiment. |
| `runs.csv` | One line per run: all percentiles, sender lag, fallbacks, processors used, garbage collection. |
| `raw/*.hlog`, `raw/*.seconds.csv` | The full HdrHistogram of each run, and its p99 second by second. |
| `summary.md`, `charts/*.svg` | Tables and charts, made from the files above by a program (`Report`), never by hand. |

`env.txt` is written by a script (`prahari-bench/scripts/capture-env.sh`), so it's never forgotten. (Until 2026-12-30 it also counted new result files as uncommitted code, so most folders from before say "yes".) Scripts are bash. On Windows, run them in Git Bash (D-1).

One script runs every experiment: `prahari-bench/scripts/run.sh <experiment>`. Its results go to `prahari-bench/results/<date>-<experiment>/`.

---

## 2. Micro-benchmarks (JMH)

**JMH** (Java Microbenchmark Harness) is the standard tool for timing small pieces of Java code correctly. It handles warm-up, runs each benchmark in separate JVMs (**forks**, because JIT decisions differ from one JVM to another), and protects against two classic traps:
- **Dead-code elimination:** if a result is never used, the JIT may delete the code being timed. Always return results or pass them to JMH's `Blackhole`.
- **Constant folding:** if inputs are constants, the JIT may compute the answer once at compile time. Keep inputs in a JMH `@State` object.

**Default settings:** 1 to 2 forks, 3 to 5 warm-up and 5 measured iterations of 1 second. The first plan was 3 forks and 10 iterations of 2 seconds; the shorter runs separate everything we compare, and the error is always reported. Run with `-prof gc` to get **bytes allocated per operation** (`gc.alloc.rate.norm`). For the counter benchmarks this must be about 0, which cross-checks NFR-7 from a second angle (the main check is [test TS-10](08-test-plan.md#49-ts-10-hot-path-allocation-nfr-7)).

| Benchmark | What it measures | Variants | Notes |
|---|---|---|---|
| **Counter read+update** | One "read then add" on one key | 1 window vs all 3 windows; key in a small map (fits in CPU cache) vs 200,000 keys (cache misses) | The large map is the realistic one. |
| **Distinct counter** | Add a payer and read the distinct count | Set of 10, 1,000 and 9,999 values; saturated | Shows how cost grows with set size. |
| **Rule evaluation** | Evaluate compiled rules on ready-made facts | One simple rule (`amount > X`) vs one complex rule (8 conditions, counters, profile fields) vs the full standard rule set | Only the ten standard rules were measured, not the variants. |
| **Compiler** | Parse + type-check + compile | 1 rule; a 200-rule set | This runs on publish, not per request, but it decides how fast hot swap can be. |
| **Journal encode** | Turn one decision record into bytes, including CRC32C | Typical record; record with many facts | Done on the journal writer thread. **Not built:** the journal as a whole is measured instead (entry 6). |
| **Queue handoff latency** | Time from `offer` on a producer to `poll` on the consumer | `ArrayBlockingQueue`, JCTools `MpscArrayQueue`, our MPSC; 1, 4 and 16 producers | Use JMH's `SampleTime` mode to get percentiles, not just an average. |

JMH reports a score with an error range. Report both. If two variants' error ranges overlap, say "no clear difference", not "A is faster".

---

## 3. Macro-benchmarks (the load harness)

Macro-benchmarks drive the whole engine with realistic traffic from the simulator, at fixed rates, using the open-model sender (§1.1).

### 3.1 Two levels

| Level | What's included | Requirement | Why both |
|---|---|---|---|
| **Engine-only** | The harness calls the core's decide method in-process, from virtual threads launched at the intended send times. No network, no gRPC. | NFR-2: p99 ≤ 500 µs at 5,000 req/s | Shows the cost of Prahari's own design (shards, scatter-gather, rules). |
| **End-to-end gRPC** | A separate load-generator process sends real gRPC calls to the server on port `9090`. | NFR-1: p99 ≤ 5 ms at 5,000 req/s | What a real caller sees. The difference from engine-only is the network and serialisation cost. |

### 3.2 Rates and finding the knee

Run each level at **1,000, 5,000, 10,000 and 20,000 req/s**. Then add steps between to find the **knee**: the rate where latency suddenly shoots up because a resource (CPU, a queue, a shard thread) is full.

Stop increasing the rate when either:
- p99 is more than 10 times the p99 at 1,000 req/s, or
- fallbacks are above 0.1% of requests.

The knee rate is the honest "maximum throughput" of the setup. Don't report a throughput number above the knee.

**Each point:** 8 s warm-up + 12 s measured, 5 runs, standard rule set, simulator in its default population (200,000 users), fixed seed.

**Client timeout:** the load generator gives up on a request after 1 s and records it as an error with latency 1 s. With a 20 ms server time limit this should never happen. If it does, it means a stall outside Prahari's control (GC, OS, network) and is worth investigating (D-2).

### 3.3 Charts

| Chart | Axes | What it shows |
|---|---|---|
| **Latency vs throughput** | x = offered rate (req/s), y = latency (log scale); lines for p50, p99, p99.9 | Where the knee is. The main chart of the project. |
| **Percentile distribution** | x = percentile (50%, 90%, 99%, 99.9%, 99.99%, spaced so the tail is readable), y = latency | The shape of the tail at 5,000 req/s. One line per level. |
| **Latency over time** | x = time (s), y = p99 per second | Warm-up, GC pauses, publish storms. |
| **Fallback rate vs throughput** | x = offered rate, y = % fallback | When load shedding starts. |

---

## 4. Comparison experiments (the interview gold)

A single number ("p99 = 2 ms") means little on its own. A comparison ("the same workload, measured the same way, with design A vs design B") shows you understand *why* the design is fast. Every design decision in the [design doc §16](03-design-doc.md#16-alternatives-considered) that claims a speed benefit gets an experiment here.

Each experiment lists:
- **Hypothesis:** what we expect and why. Written *before* measuring, so we can't fit the story to the result. Being wrong is fine and makes a good interview story.
- **Setup:** what changes and what stays fixed.
- **Metric:** what we record.
- **Chart:** what we draw.

Unless stated otherwise: engine-only level, 5,000 req/s, standard rule set, 5 runs, default config.

### Experiment 1: in-memory sharded counters vs Redis

| | |
|---|---|
| **Hypothesis** | In-process counters give much lower p50 and p99 than Redis, because they remove a network round trip and serialisation per request. Redis will also add tail latency from the network and its client. |
| **Setup** | A `RedisStore` behind the same interface as the in-memory stores. To keep the **same semantics** as Prahari's atomic read-then-add, one Lua script per key reads and updates all counters of that key in one step. The scripts of a request are sent together, in one round trip (D-3). Same traffic, same counters. Both sides run without rules and journal, in Linux containers next to Redis. |
| **Metric** | p50/p99/p99.9/max per decision; throughput knee for each store. |
| **Chart** | Latency vs throughput, two lines per percentile (in-memory vs Redis). |
| **Fairness notes** | Docker on Windows runs inside a virtual machine. A JVM outside it reaches Redis only through a proxy, which costs more than Redis itself. So the JVM runs inside too, and so does Prahari's side of the comparison. The price: this virtual machine wakes threads late, so its tail latencies say more about it than about either store. Medians and throughput can be compared. Also say clearly what Redis gives that Prahari doesn't: state shared between many machines and survival of an engine crash. This is a tradeoff, not a knockout ([ADR-002](adr/ADR-002-in-memory-counters.md)). |
| **Result** ([data](../prahari-bench/results/2026-12-30-redis/summary.md)) | **Confirmed, by a factor of 2 to 3 in the median.** Inside the same Linux virtual machine: p50 at 1,000/s 141 µs in memory and 272 µs in Redis, at 2,500/s 118 and 222 µs, at 5,000/s 70 and 224 µs. p99 at 1,000/s 323 and 647 µs, at 2,500/s 0.28 and 1.2 ms. At 5,000/s both tails are mostly the virtual machine (3.2 and 5.4 ms, ranges overlap), so no claim there. Flat out, Redis did 21,700 requests/s from 32 threads over one connection; the shards were not run flat out in there, because their counters would have filled its small memory. Most of the time in memory is not counting either: it is waking threads. |

### Experiment 2: single-owner shards vs locks vs ConcurrentHashMap + atomics

| | |
|---|---|
| **Hypothesis** | At low rates all three are similar. As threads and rate grow, the lock-based map's p99 rises sharply because threads wait for each other. `ConcurrentHashMap` + atomics stays fast but loses something important: there is no per-shard order of events, so exact recompute (FR-41) no longer works. Single-owner shards keep both speed and determinism. |
| **Setup** | Three counter-store versions behind the same interface: (a) single-owner shards (the design); (b) one `HashMap` per stripe guarded by a `ReentrantLock` (16 stripes); (c) `ConcurrentHashMap` with per-key `compute` for read-then-add. Request threads: 8, 32, 128. Rates: 1k, 5k, 10k, 20k. |
| **Metric** | p99, p99.9; throughput knee; and a determinism column: does the [TS-04](08-test-plan.md#43-ts-04-determinism-fr-40-fr-41-nfr-4) recompute check pass (yes/no)? |
| **Chart** | p99 vs request-thread count, one line per version. A small table for the determinism column. |
| **Result** ([data](../prahari-bench/results/2026-12-29-locks/summary.md)) | **Not confirmed: speed is no reason for shards.** At fixed rates all three are equal within the noise: p99 at 5,000/s is 83 µs (shards), 82 µs (locks) and 80 µs (map); at 20,000/s 49, 65 and 64 µs with overlapping ranges. Flat out with 32 threads, shards and 16 lock stripes do about the same (559,000 and 595,000 requests/s) and the map does 1.45 million, because a hand-over to another thread costs more than a short wait. 10,000/s was left out, and the numbers of request threads (8, 32, 128) were compared flat out only. What shards do give: one order of events per shard, which exact replay needs, and counter code that only ever runs on one thread. The map has no such order. Locks could number events inside each stripe, so they would be a fair second choice. See [ADR-003](adr/ADR-003-single-owner-shards.md). |

### Experiment 3: queue implementations

| | |
|---|---|
| **Hypothesis** | `ArrayBlockingQueue` is slowest because it uses one lock for both ends. JCTools `MpscArrayQueue` is fastest. Our hand-written MPSC lands close to JCTools if it's correct. |
| **Setup** | Swap the shard queue type in config. Producers: 1, 4, 16, 64. Plus the JMH queue handoff benchmark (§2). Only queues that pass [TS-09](08-test-plan.md#48-ts-09-queue-implementations) are measured. |
| **Metric** | Handoff latency percentiles (JMH); engine p99 at 5k and 20k req/s. |
| **Chart** | Bar chart of handoff p99 per queue per producer count; latency vs throughput with one line per queue. |
| **Outcome** | The fastest *correct* queue becomes the default ([design doc §5](03-design-doc.md#5-threading-model)). |
| **Interim result (M2, micro only)** | Hypothesis half right. `ArrayBlockingQueue` is clearly slowest. Our ring and JCTools are tied within error, so "JCTools is fastest" was not confirmed. Our ring is the default; see §7.2 entries 2–3. Handoff percentiles (`SampleTime`) and the engine-level runs come with M12. |
| **Result, micro** ([data](../prahari-bench/results/2026-12-30-jmh/summary.md)) | `ArrayBlockingQueue` clearly loses once several threads send: with 4 callers a hand-over takes 3.2 µs at p50 and 189 µs at p99, against 0.4 and 0.8 µs for both others. With one caller all are close (0.2 to 0.3 µs at p50). JCTools and our ring are tied. |
| **Result, whole engine** ([data](../prahari-bench/results/2026-12-29-queues/summary.md)) | No clear difference. p99 at 5,000/s: 96 µs (`ArrayBlockingQueue`), 100 µs (JCTools), 100 µs (ours); at 20,000/s 83, 87 and 80 µs, with overlapping ranges. The queue is too small a part of a decision to matter at these rates. |

### Experiment 4: G1 vs Generational ZGC

| | |
|---|---|
| **Hypothesis** | G1 (the default collector) gives slightly better throughput. ZGC gives a lower p99.9 and max, because its pauses are very short. Because the shard hot path allocates nothing, the difference may be smaller than people expect. |
| **Setup** | `-XX:+UseG1GC` vs `-XX:+UseZGC` (in Java 25, ZGC is generational). Same heap size. End-to-end level, at 5k and at the knee rate. GC logging on (§5). |
| **Metric** | p99, p99.9, max; GC pause times and counts from the GC log; CPU use; allocation rate. |
| **Chart** | Percentile distribution, one line per GC. Table of pause stats. |
| **Result** ([data](../prahari-bench/results/2026-12-29-gc/summary.md)) | **Confirmed for the tail: ZGC.** Engine level, a day of counters, 1.3 GB heap. p99.9 at 5,000/s: ZGC 0.23 ms, G1 9.0 ms, G1 with a 5 ms pause goal 2.8 ms. At 20,000/s: 3.8, 26.8 and 4.8 ms. Longest pause at 20,000/s: ZGC 0.035 ms, G1 31 ms, G1 with the goal 6.4 ms. A 31 ms pause is longer than the whole time limit. G1 is not worse everywhere: p50 is the same, it allocates about a quarter less per request, and with the goal its p99.99 at 5,000/s is better (4.1 against 8.5 ms). |

### Experiment 5: shard count scaling

| | |
|---|---|
| **Hypothesis** | Throughput grows with shards up to about the number of free CPU cores, then flattens or drops, because shards compete with request threads and the load generator. |
| **Setup** | Shard count 1, 2, 4, 8. Record the core count. Rates up to the knee. |
| **Metric** | Knee throughput and p99 at 5k for each count. |
| **Chart** | Knee throughput vs shard count (with the "perfect scaling" line for comparison); p99 vs shard count. |
| **Result** ([data](../prahari-bench/results/2026-12-29-shards/summary.md)) | **Not confirmed up to 20,000/s.** With 1, 2, 4, 6 and 8 shards p99 is 79, 81, 64, 76 and 77 µs at 5,000/s, and 51 to 56 µs at 20,000/s. One shard thread is far from busy at these rates, so more of them change nothing. The knee for each count was not measured. |

### Experiment 6: latency during a rule-set publish storm

| | |
|---|---|
| **Hypothesis** | Publishing is cheap for the request path (one `AtomicReference` swap), so p99 barely changes. Compiling uses some CPU on the admin thread, which may show up slightly at high publish rates. |
| **Setup** | 5k req/s. Publish a new rule set every 1 s, every 100 ms, and every 10 ms, compared with no publishes. Run the [TS-05](08-test-plan.md#44-ts-05-rule-set-and-profile-hot-swap-fr-5-fr-10-fr-23-fr-34) "no mix" check on the journal afterwards, so the benchmark also proves correctness under load. |
| **Metric** | p99, p99.9 vs publish rate; compile time per publish; number of mixed decisions (must be 0). |
| **Chart** | Latency over time with publish moments marked; bar chart of p99 per publish rate. |
| **Result** ([data](../prahari-bench/results/2026-12-29-publish/summary.md)) | **Confirmed.** p99 is 96 to 97 µs without publishes, and with one every second, every 100 ms and every 10 ms. Compiling ten rules takes 2.0 ms when it happens rarely and 0.16 ms when it happens all the time, because Java has optimised it by then. That no decision mixes two rule sets is checked by TS-05, not in this run. |

### Experiment 7: journal group-commit interval and fsync cost

| | |
|---|---|
| **Hypothesis** | Because the response doesn't wait for fsync, decision latency barely changes between 1 ms, 5 ms and 20 ms intervals. What changes is the number of fsyncs per second and the amount of data at risk in a crash (NFR-5). "fsync every record" would be far slower in journal throughput and would cause the writer to fall behind. |
| **Setup** | Group-commit interval 1 ms, 5 ms (default), 20 ms, plus "fsync every record" as the extreme. 5k and 20k req/s. Record the disk type (NVMe or SATA SSD) and file system. |
| **Metric** | Decision p99; fsync latency histogram (time each fsync call); fsyncs per second; **journal lag** (records waiting in the writer queue); data at risk = interval × rate. |
| **Chart** | Table per interval; fsync latency distribution; journal lag over time. |
| **Note** | fsync speed differs a lot between operating systems and disks. Some laptop disks also cache writes in a way that makes fsync look faster than it really is. Report what was measured and on what. |
| **Result** ([data](../prahari-bench/results/2026-12-29-commit/summary.md)) | **Confirmed.** p99 is 73, 94 and 95 µs for 1, 5 and 20 ms at 5,000/s, with overlapping ranges. A record is safe on disk after 2.6, 6.5 and 21 ms (p50), with 396, 158 and 46 fsyncs per second. One fsync per record manages about 1,800 per second: at 5,000/s records wait 9 seconds for the disk, and at 20,000/s 91% of the requests are turned away because the journal is full. 5 ms stays the default. |

### Experiment 8: shard by key hash vs co-locating by user ID

| | |
|---|---|
| **Hypothesis** | Putting `user` and `pair` keys on the user's shard ([design doc §17](03-design-doc.md#17-risks-and-open-questions)) cuts shards touched per request from about 4 to about 3, which lowers p99 from scatter-gather. Device keys stay on their own shard by device ID, because device rules count across users. The risk is uneven load if some users are very active. |
| **Setup** | Two routing modes: by key hash (the design), and by user ID for `user` and `pair` keys (payee and device keys still by hash). Same traffic. |
| **Metric** | Average shards touched per request; p50/p99; per-shard share of events (load balance); max queue depth per shard. |
| **Chart** | p99 per mode; bar chart of events per shard per mode. |
| **Outcome** | If co-location wins clearly, write an ADR and update the design doc. |
| **Result** ([data](../prahari-bench/results/2026-12-30-pairs/summary.md)) | **Fewer shards per request, but hardly faster.** 2.98 becomes 2.44. p99 at 5,000/s goes from 82 to 79 µs, at 20,000/s from 66 to 64 µs; flat out 586,000 becomes 656,000 requests/s. Too little for a second routing rule, so keys stay where their hash puts them. Load per shard was not measured. |

### Experiment 9: V1 full replay vs V2 snapshot recovery

| | |
|---|---|
| **Hypothesis** | Full replay time grows in a straight line with journal size. Snapshot recovery stays roughly constant, since it replays at most 5 minutes of journal after the latest snapshot. Target: at least 5x faster (NFR-9). Full replay of a 24-hour journal of 5 million decisions must finish under 60 s (NFR-8). |
| **Setup** | Journals of 6, 12 and 24 hours at the NFR-8 pace (5 million decisions per 24 hours, about 58 req/s), generated in fast-forward mode ([simulator spec](10-simulator-spec.md#3-run-modes)). Measure from process start to "decision port open". Also one 24-hour journal at 1,000 req/s (about 86 million decisions) to show why snapshots are needed at high rates. V2: same journals with snapshots every 5 minutes. Also measure the snapshot pause: p99 during a live run while snapshots are taken. |
| **Metric** | Recovery time (seconds); replay rate (events/s); live p99 with and without snapshot pauses. |
| **Chart** | Recovery time vs journal hours, one line per method. |
| **Result, V1 part** ([data](../prahari-bench/results/2026-12-30-recovery/recovery.txt)) | 5,011,200 decisions of 200,000 users over 24 hours, 1,824 MB: **21.0 to 22.2 s** in five runs, about 233,000 decisions per second (NFR-8: under 60 s). Afterwards 3.0 million counter keys need **about 710 MB of heap** (NFR-6: under 2 GB). The journal was in the file cache. 1,000/s over a day was not measured. |
| **Result, V2 part** ([data](../prahari-bench/results/2026-12-30-recovery-snapshots/summary.md)) | **Confirmed.** Full replay of 6, 12 and 24 hours takes 7.6, 14.2 and 24.3 s, so it grows with the journal. From snapshots it takes **0.87, 0.93 and 0.95 s**: about **25 times faster** for a whole day, and nearly the same for every length. Only 53,000 of 5 million decisions are replayed: 5 minutes for the counters and 10 for the remembered answers. |
| **Result, the pause** ([data](../prahari-bench/results/2026-12-30-snapshots/summary.md)) | A snapshot every 3 seconds, 100 times as often as in normal use, does not show in p99: 85 µs without and 77 µs with them at 5,000/s, 71 and 71 µs at 20,000/s. It holds up a single message for 0.1 ms (median), at most 0.31 ms. Copying a shard of 7.5 MB takes 10 ms in small steps, writing it 22 ms on another thread. |

### Experiment 10: back-test impact on live latency

| | |
|---|---|
| **Hypothesis** | A back-test running on its own low-priority thread, with its own private counters, raises live p99 only a little. On a laptop with few cores it will compete for CPU. |
| **Setup** | Live traffic at 5k req/s. Start a back-test over 24 hours of journal. Compare with no back-test. If impact is too high, retest with the back-test limited (for example a rate limit on replay speed). Note: Java thread priority is only a hint, and on Linux it often does nothing, so don't rely on it alone. |
| **Metric** | Live p99 and p99.9 with and without the back-test; back-test speed (journal events replayed per second). |
| **Chart** | Latency over time with the back-test start and end marked. |
| **Pass rule** | FR-43 says "not noticeably". We define that as: live p99 rises by no more than 10% (D-4). |
| **Result** ([data](../prahari-bench/results/2026-12-30-backtest/summary.md)) | **No clear difference.** Over gRPC p99 is 0.62 ms alone (0.58 to 0.67) and 0.69 ms while back-tests run one after another (0.43 to 0.74). Inside Prahari it is 115 µs in both cases. The median of the end-to-end numbers is 12% higher, just over the limit, but the ranges overlap, so three runs on this laptop can neither confirm nor rule out the 10%. Entry 20 is the more exact measurement of the engine: +4%. |

### Experiment 11: one giant payee, whole or split (V2)

| | |
|---|---|
| **Hypothesis** | If most payments go to one payee, its shard gets much more work than the others and becomes the bottleneck. Splitting the payee ([ADR-013](adr/ADR-013-split-payees-exchange-sums.md)) gives every shard the same share again. |
| **Setup** | Engine-only, 20,000 req/s, 6 shards, 3 runs. Three kinds of traffic: the usual one; 60% of payments to one payee; the same with that payee split. All of it twice: with the real shards, and with shards that need 80 µs longer for every message. The second half is a **model**, not a measurement of Prahari: it stands for a machine or a rule set that brings one shard to its limit. |
| **Metric** | p50 and p99; fallbacks; how busy the busiest shard is, its share of all messages, its longest queue. |
| **Chart** | Latency by percentile, one line per configuration. |
| **Result, real shards** ([data](../prahari-bench/results/2026-12-30-hotkeys/summary.md)) | **A hot payee is no problem at this rate.** Its shard gets 25.8% of all messages instead of 16.8%, but is busy for only 1.9% of the time. p99 is 66 µs with the usual traffic, 58 µs with the hot payee and 56 µs with the split one, with overlapping ranges. Splitting brings the share back to 16.8%. |
| **Result, slowed shards** (same data) | **Confirmed, in the model.** The usual traffic keeps the busiest shard 80.6% busy, p99 is 2.3 ms. With the hot payee that shard is at 98.9%, its queue is full (4,099 messages) and **77% of all requests end in a fallback**. With the split payee there are **no fallbacks**, p99 is 2.1 ms and the shard is 80.5% busy, as with the usual traffic. |
| **What it means** | Splitting works, but at these rates a laptop does not need it. The first try slowed the shards by 40 µs: the hot shard was 62% busy instead of 41%, and p99 showed no clear difference. The delay was then raised until one shard was not enough, because that is the case that splitting is for. |

### Experiment 12: how long until an outcome counts (V2)

| | |
|---|---|
| **Hypothesis** | A decision knows about a failed payment well within a second, at any rate that one machine sees. After a pause, the feed catches up much faster than new outcomes arrive. |
| **Setup** | The whole server with Kafka in Docker, all on one laptop, 3 runs. 100, 1,000 and 5,000 outcomes per second for 12 seconds each. About 20 times per second one of them is the first failure of a new user, and that user asks for a decision again and again until the answer changes. Then 200,000 outcomes as fast as Kafka takes them. |
| **Metric** | Time from sending an outcome until the first decision that knows it: p50, p99, longest. Outcomes counted per second when many wait. |
| **Chart** | None: three rates, three numbers. |
| **Result** ([data](../prahari-bench/results/2026-12-31-outcomes/summary.md)) | **Confirmed.** p50 is 5 to 7 ms and p99 about 9 ms at every rate; the longest of about 2,300 took 20 ms. Up to 5 ms of this is the sender, which collects messages before it sends them. Many at once: **38,000 per second**, so a pause of one hour at 1,000 per second is made up for in about 1.6 minutes. |
| **What it means** | The feed is not what makes a chargeback late: the bank is, by hours or days. The numbers are for a Kafka with one broker on the same machine. A real one with copies on other machines is slower. Each p99 comes from about 260 values, so it is the third longest of them: a size, not a precise number. |

---

## 5. Allocation profiling and GC logs

### 5.1 JFR (Java Flight Recorder)

JFR is a profiler built into the JDK with very low overhead. Use it on any macro-benchmark run:

```bash
java -XX:StartFlightRecording=duration=180s,filename=run.jfr,settings=profile \
     -jar prahari-server.jar
```

Then:

```bash
# List allocation samples (which code allocates, and how much)
jfr print --events jdk.ObjectAllocationSample run.jfr | less

# Summary of all event types in the recording
jfr summary run.jfr
```

Or open `run.jfr` in **JDK Mission Control** (a free GUI) and look at the "Memory" and "Allocations" pages.

**How to read it:**
- Group allocations by **thread**. Shard threads (`prahari-shard-*`) should show nothing. Request threads will allocate (gRPC messages, futures, the decision record), which is fine.
- Group by **top stack frame** to find which method allocates most.
- Compute **bytes allocated per decision** = allocation rate ÷ throughput. Track it over time: if a code change doubles it, you'll see it here before you see GC pauses.

### 5.2 GC logs

Turn on GC logging for every macro-benchmark run:

```bash
-Xlog:gc*:file=gc.log:time,uptime,level,tags
```

**How to read it (the basics):**
- Each collection prints a line with its type and pause time. In G1 look for `Pause Young` lines and their duration in ms. In ZGC most work runs alongside the program; look at the short pause lines.
- Look at **how often** collections happen and **how long** pauses are. Five 2 ms pauses per second and one 50 ms pause per minute have very different effects on p99.9.
- Line up pause times with the latency-over-time chart. If p99.9 spikes match GC pauses, GC is the cause.
- **Heap after GC** should be flat in steady state. If it keeps climbing, something is leaking (for example eviction isn't working, FR-20).

---

## 6. Results template

`Report` writes the `summary.md` of every experiment from `runs.csv`: one row per configuration and rate, with the median of the runs and the lowest and highest p99 and p99.9.

```markdown
| Configuration | Requests/s | p50 | p99 (min–max) | p99.9 (min–max) | max | inside p99 | fallbacks | runs |
|---|---|---|---|---|---|---|---|---|
| G1 | 5,000 * | … µs | … µs (… µs–… µs) | … ms (… ms–… ms) | … ms | … µs | 0.000% | 5 |
```

*Inside* is the time in `decide` alone, without the way from the sender to it. A second table has everything else that was measured: processors used, bytes per request, garbage collection pauses, fsync times.

**Charts** (SVG, so that they stay sharp and small in Git): latency against rate, latency by percentile, and p99 of each second including the warm-up.

---

## 7. Results log

Fill this in as results come in. Never delete an old entry; if a number turns out wrong, add a new entry that says so and why. The history is part of the evidence.

### 7.1 Reference machine

| Field | Value |
|---|---|
| Machine | Laptop |
| CPU / cores | Intel Core i5-11400H, 6 cores / 12 threads, 2.7 GHz base |
| RAM | 16 GB |
| Disk | NVMe SSD |
| OS | Windows 11 |
| JDK | Java SE 25.0.2 (HotSpot, build 25.0.2+10-LTS-69) |
| Load generator | Same machine, in its own process since M9 |

### 7.2 Entries

| # | Date | Experiment | Result folder | Headline result | Status |
|---|---|---|---|---|---|
| 1 | 2026-12-24 | M1 counter table (JMH, `CounterTableBenchmark`) | `prahari-bench/build/results/jmh/` (not archived) | One `readAndAdd`: user table (7 counters) **103 ns** at 10k keys, **277 ns** at 200k keys; payee table with distinct sets **204 ns** / **328 ns**. A rerun on the same day under background load gave 142 / 316 / 302 / 508 ns: treat these as rough until the D-6 protocol is run. | Quick run (`@Fork(1)`), not the §2 defaults |
| 2 | 2026-12-24 | Experiment 3, queue throughput (JMH, `QueueBenchmark`, capacity 1,024) | `prahari-bench/build/results/jmh/` (not archived) | Messages moved per µs (= million/s), mean ± 99.9% error. **4 producers:** ABQ 8.5 ± 1.4, JCTools 15.8 ± 2.7, ours 15.7 ± 3.7. **1 producer:** ABQ 12.1 ± 3.2, JCTools 65.6 ± 52.0, ours 79.3 ± 61.0. Ours and JCTools are tied within error; both about 2× ABQ with 4 producers. | Quick run: `@Fork(1)`, 3 × 1 s warm-up, 5 × 1 s measured. Large error at 1 producer |
| 3 | 2026-12-24 | TS-09 stress, 8 producers × 10 million messages, capacity 1,024 (`MessageQueueStressTest`) | Test output | All three: every message exactly once, per-producer order kept. Wall time (includes boxing each message as a `Long`): ABQ 22.0 s (3.6 M msg/s), JCTools 43.7 s (1.8 M msg/s), ours 15.4 s (5.2 M msg/s). | Pass. **Default queue: ours** (`PRAHARI_RING`) |
| 4 | 2026-12-26 | M4 first engine-only latency (`:prahari-sim:decisionDemo`): 100,000 made-up requests at a fixed 5,000/s, 6 shards, 6 rules, after a 100,000-request warm-up | Console output (not archived) | Time inside `decide`: p50 **19 µs**, p99 **75 µs**, p99.9 171 µs, max 12.1 ms. From the scheduled send time: p50 26 µs, p99 99 µs, p99.9 5.0 ms. No fallbacks. | One run; sender and engine on the same laptop. Below the NFR-2 target (500 µs), but not yet a D-6 measurement |
| 5 | 2026-12-26 | Same, with shard 0 stalled for the whole run | Console output (not archived) | 4.1% `FALLBACK_TIMEOUT` until the shard's queue filled, then 45.8% `FALLBACK_OVERLOAD` answered at once; the rest normal. p99 20.2 ms, p99.9 20.8 ms, **max 35.2 ms**. All 200,000 requests have a journal record. | The max is over the NFR-3 bound (time limit + 1 ms). Cause not looked into yet; NFR-3 is not met until M12 explains it |
| 6 | 2026-12-26 | M5 journal writer (`:prahari-bench:journalBenchmark`), 388-byte records, one run of 8 s or less per row, on the laptop's NVMe SSD (NTFS) | Console output (not archived) | **Flat out: 223,555 records/s** (87 MB/s, 256 records per fsync). **One fsync per record: 1,596 records/s**, so group commit gives about 140×. fsync at 5,000/s: p50 0.68 ms, p99 1.39 ms, max 4.3 ms. Hand-over to durable at 5,000/s: p50 6.6 ms, p99 8.0 ms, max 11.2 ms; at 20,000/s: 6.6 / 8.6 / 22.2 ms. | Quick run, not a D-6 measurement. The wait is above the 5 ms interval: see §7.3 |
| 7 | 2026-12-26 | NFR-5, killing the process (`JournalCrashTest` with `-Dprahari.crash.runs=40`), about 2,000 decisions/s | Test output | 40 hard kills, 73,789 answered requests, 171 not in the journal. Oldest lost answer before the kill: median 0 ms, **max 3.0 ms**. No corruption reported. | Pass (limit 10 ms, D-8). It tests a small test process, not the server, which doesn't exist yet |
| 8 | 2026-12-27 | NFR-8, recovery from a 24-hour journal of 5 million decisions, 1,257 MB, 6 shards, 6 rules (`:prahari-bench:recoveryBenchmark`) | Console output (not archived) | **14.3 to 15.6 s** in four runs (about 340,000 decisions/s), on one thread. Before the change in §7.3 it took 26 to 30 s in three runs, and once 68.5 s. | Pass (limit 60 s). The journal was still in the file cache, so a cold start will take longer. Made-up traffic; again in M12 |
| 9 | 2026-12-27 | NFR-4, determinism (`DeterminismTest`), 200 seeds, 1 to 64 request threads, 1 to 8 shards | Test output | 400,000 decisions and 2.85 million counter values replayed in shard order: **0 mismatches**. The same journals in global order: **335,796 mismatches**, in 197 of 200 seeds. | Pass. Runs on every build |
| 10 | 2026-12-27 | NFR-5 again, each process now recovering from the journal of the ones killed before it, 40 kills | Test output | 74,733 answers, 197 not in the journal. Oldest lost answer before the kill: median 0 ms, **max 10.03 ms**. Every decision after a restart replays exactly. | On the limit: one kill was 0.03 ms over the 10 ms of D-8. Entry 7 had a max of 3.0 ms. Look at the spread again in M12 |
| 11 | 2026-12-27 | Entries 4 and 5 again, to see whether M6 slowed decisions down | Console output (not archived) | Healthy: p50 21 µs, p99 69 µs, max 18.3 ms. One shard stalled: p99 20.2 ms, max 33.7 ms. | No change. The NFR-3 maximum is still open for M12 |
| 12 | 2026-12-28 | M7 simulator, one simulated day of 200,000 users in fast-forward mode, 10 rules (`prahari-sim run --mode fast-forward --rate natural --duration 24h --seed 42`) | Console output (not archived) | 856,298 requests, 2.00% fraud, in **18.6 s** (a small second run at the same time). Not simply allowed: takeover 86%, card testing 89%, payee spree 61%, mule 26% of requests; ordinary honest traffic 37 of 833,329. On simulated traffic only. | First look. The real detection report comes with M10 |
| 13 | 2026-12-28 | NFR-8 again, now with simulated traffic: 5,011,200 decisions, 200,000 users, 10 rules, 1,824 MB (`:prahari-bench:recoveryBenchmark`) | Console output (not archived) | **31.7 s** (158,000 decisions/s), one run. | Pass (limit 60 s), but twice as long as entry 8. The records are bigger, there are 10 times as many users, and the biggest merchants have many different payers |
| 14 | 2026-12-28 | Entries 4 and 5 with simulated traffic, 20,000 users and 10 rules, once with each garbage collector (`:prahari-sim:decisionDemo`) | Console output (not archived) | Healthy, inside `decide`: **G1** (Java's default) p50 32 µs, p99 187 µs, p99.9 5.1 ms, max 22.1 ms, 2 timeouts. **ZGC** p50 30 µs, p99 102 µs, p99.9 0.7 ms, max 13.4 ms, no timeouts. Shard stalled: max 35.2 ms with G1, 24.7 ms with ZGC. | Explains most of the open NFR-3 maximum: see §7.3. Sender lag at p99.9 was 14 ms with G1, so by D-2 that run is not valid as a latency result. With ZGC it was 0.12 ms |
| 15 | 2026-12-28 | M9, first end-to-end run over gRPC: 1,000/s for 20 s, 200,000 users, 10 rules, ZGC, twice | Console output (not archived) | From the planned send time: p50 **0.36 to 0.39 ms**, p99 **1.3 to 1.7 ms**, p99.9 3.4 to 4.1 ms, max 18.3 ms. Inside Prahari: p50 53 µs, p99 0.2 ms. No fallbacks, every request answered. | Quick runs; server, sender and Postgres on the same laptop |
| 16 | 2026-12-28 | Same at 5,000/s for 12 s, four runs with each garbage collector, 4 connections | Console output (not archived) | Inside Prahari after the first 4 s: **ZGC** p50 30 to 32 µs, p99 0.11 to 1.0 ms, p99.9 0.6 to 5.6 ms, max 4.6 to 14.3 ms. **G1** p50 29 to 30 µs, p99 0.10 to 0.12 ms, p99.9 0.4 to 0.6 ms, max 6.8 to 10.2 ms. Up to 11,000 requests of the first 4 s got no answer in time. | **No end-to-end number at this rate:** the sender was more than 1 ms late at p99.9, so by D-2 these runs are not valid for NFR-1. The laptop also ran other programs |
| 17 | 2026-12-28 | NFR-3, `DeadlineLoadTest` strict version: 5,000/s for 40 s, shards stop at random for up to 40 ms, three runs | Test output | Later than 21 ms: 49, 11 and 28 of 200,000 answers. Worst 29.8 ms. | **Fail.** 99.98% are in time, the requirement says all. Open for M12 |
| 18 | 2026-12-28 | Server process frozen for 0.3 s and 1 s at 5,000/s, ZGC | Console output (not archived) | Requests without an answer: with 1 connection 4,174 and 7,250; with 4 connections **1,426 and 5,272**, which is just the length of the freeze. | See §7.3 |
| 19 | 2026-12-29 | Experiment 10, first version: live traffic at 5,000/s with and without back-tests over 23 hours of journal that never rest, `BacktestLoadTest`, 4 runs each, alternating, 9 s measured per run, ZGC | Test output | Inside Prahari p99: **72 to 84 µs alone, 92 to 101 µs with a back-test**. End to end p99, median of 4: 661 and 782 µs, but the sender was late at p99.9 in 7 of 8 runs. No fallbacks. Back-test speed: about 300,000 records per second. At 1,000/s: 96 to 107 and 105 to 113 µs. | **Fail** (D-4): about 20% more, 10% allowed |
| 20 | 2026-12-29 | Same at 5,000/s, the back-test works a quarter of the time | Test output | Inside Prahari p99: **70 to 76 µs alone, 75 to 78 µs with a back-test** (+4%). End to end: 447 to 500 and 498 to 549 µs (+11%); the sender, on the same laptop, was late at p99.9 in 4 of 8 runs. No fallbacks. Back-test speed: about 50,000 records per second. | **Pass** inside Prahari. End to end just over the limit, and not a valid measurement: repeat in M12 |
| 21 | 2026-12-29 | What the metrics cost (M11): the engine before and after, 5 runs each, alternating, one caller, 2 rules, ZGC | Console output (not archived) | One shard message: 113 to 124 ns before, **176 to 202 ns** after. A whole decision: p50 16.8 to 17.5 µs before, 16.8 to 17.6 µs after; p99 50 to 51 µs before, 46 to 53 µs after. | About 75 ns per message, mostly for reading the time twice. Nothing to see in a decision |
| 22 | 2026-12-29 | Counting distinct payers, before and after the change in §7.3 (JMH, short trial) | Console output (not archived) | One call with 10, 1,000, 3,000 and 9,000 payers: **0.3, 4.3, 20.6 and 106 µs before, 43 to 75 ns after**, for any number. | Entry 29 has the real run |
| 23 | 2026-12-29 | Growing a counter table, before and after (one insert per call, 1 million keys) | Console output (not archived) | Longest insert **145 ms before** (at 262,144 keys), 1.5 ms after, apart from one of 5 ms. | See §7.3 |
| 24 | 2026-12-29 | NFR-3, `DeadlineLoadTest` strict version again, after the change in §7.3 | Test output | Later than 21 ms: 2 and 6 of 200,000 answers. p99.9 18.5 ms, worst 26.3 ms. Before: 11 to 49. | Pass, with the new target (§7.4) |
| 25 | 2026-12-30 | **NFR-2**, engine only, a day of counters, 10 rules, ZGC, 5 runs | [2026-12-30-engine](../prahari-bench/results/2026-12-30-engine/summary.md) | p99 at 5,000/s **70 µs** (63 to 119), p99.9 0.22 ms. At 40,000/s p99 68 µs (57 to 163), p99.9 9.0 ms, no fallbacks. | **Pass** (500 µs). From 10,000/s on the sender was late in at least one run, so those numbers are upper limits |
| 26 | 2026-12-30 | **NFR-1**, whole server over gRPC, 5 runs, each with a new server | [2026-12-30-grpc](../prahari-bench/results/2026-12-30-grpc/summary.md) | p99 at 5,000/s **0.52 ms** (0.36 to 1.1), p99.9 5.6 ms, every request answered. 10,000/s held in 4 of 5 runs with p99 0.32 to 2.6 ms; 15,000/s in 2; 20,000/s in 2. | **Pass** (5 ms). Honest limit of this setup: **5,000/s**, the highest rate that held in every run. The failed runs fell behind at once when the rate reached its full height, five seconds after the start, while Java was still optimising |
| 27 | 2026-12-30 | **NFR-6 and NFR-8**, recovery of 5,011,200 decisions, 5 runs | [2026-12-30-recovery](../prahari-bench/results/2026-12-30-recovery/recovery.txt) | **21.0 to 22.2 s**, then about **710 MB** of heap for 3.0 million keys | **Pass** (60 s, 2 GB). The slow run of 68.5 s (§7.3) did not come back in 5 runs |
| 28 | 2026-12-30 | The other experiments | [results](../prahari-bench/results/) | In §4, in the row "Result" of each experiment | |
| 29 | 2026-12-30 | All micro-benchmarks (JMH) | [2026-12-30-jmh](../prahari-bench/results/2026-12-30-jmh/summary.md) | One `readAndAdd` with 200,000 keys: user table **268 ns**, payee table with distinct payers **166 ns** (328 ns in entry 1). Distinct payers alone: 28 to 39 ns with 10 to 9,999 payers. Ten rules: 163 ns to evaluate, 76 µs to compile; 200 rules: 1.1 ms to compile. No bytes allocated per counter call. | Errors of up to 45% for the compiler and rules: orders of magnitude, not fine comparisons |
| 30 | 2026-12-30 | **FR-43**, Experiment 10 again, end to end, 3 runs each | [2026-12-30-backtest](../prahari-bench/results/2026-12-30-backtest/summary.md) | p99 0.62 ms alone, 0.69 ms with back-tests, overlapping ranges; inside Prahari 115 µs both. One fallback in 180,000 requests. | No clear difference. A first version asked for a new back-test 5 times per second and showed +55%: starting that many `curl` processes needed 2 processors by itself |
| 31 | 2026-12-30 | **NFR-9**, recovery with and without snapshots, 3 runs each | [2026-12-30-recovery-snapshots](../prahari-bench/results/2026-12-30-recovery-snapshots/summary.md) | A day of 5,011,200 decisions: **24.3 s** by full replay (23.4 to 26.8), **0.95 s** from snapshots (0.94 to 1.08). | **Pass** (5x): about 25x |
| 32 | 2026-12-30 | What snapshots cost while decisions are made, 3 runs each, engine only | [2026-12-30-snapshots](../prahari-bench/results/2026-12-30-snapshots/summary.md) | One message waits 0.10 ms (median) and at most 0.31 ms for a snapshot. p99 unchanged with a snapshot of every shard every 3 s. | At 20,000/s without snapshots the sender was late in one run, so that number is an upper limit |
| 33 | 2026-12-30 | **FR-57**, Experiment 11, one payee with 60% of all payments, 3 runs each, engine only | [2026-12-30-hotkeys](../prahari-bench/results/2026-12-30-hotkeys/summary.md) | Real shards: no difference in p99 (56 to 66 µs), the hot shard is 1.9% busy. Shards slowed by 80 µs: **77% fallbacks** with the hot payee, **none** when it is split. | The slowed shards are a model. In some runs the sender was late, so those latencies are upper limits |
| 34 | 2026-12-31 | **NFR-5** again, 40 kills, half of them within 100 ms of the first answer, after the change in §7.3 | Test output | 39,243 answers, 123 not in the journal. Oldest lost answer before the kill: median 0 ms, **max 3.0 ms**. The real server (`ServerCrashTest`), 10 kills, 20,284 answers: median 0.2 ms, **max 2.8 ms**. | **Pass** (10 ms). Entry 10 had a max of 10.03 ms |
| 35 | 2026-12-31 | Experiment 12, how long until an outcome counts, 3 runs, whole server with Kafka | [2026-12-31-outcomes](../prahari-bench/results/2026-12-31-outcomes/summary.md) | p50 **5.1 to 7.0 ms**, p99 **8.6 to 9.6 ms** at 100 to 5,000 outcomes/s, longest 20 ms. 200,000 at once: **38,176 per second**. | Kafka on the same machine, one broker |

### 7.3 Surprises

Things that didn't match the hypothesis. These make the best interview stories, so write them up even when they're embarrassing.

| Date | Experiment | Expected | Got | Why (once understood) |
|---|---|---|---|---|
| 2026-12-24 | TS-09 stress, 8 producers | JCTools fastest | JCTools slowest of the three in the stress test (1.8 M msg/s vs 5.2 for ours), while tied with ours in JMH | Not understood yet. The stress test runs 8 spinning producers plus a consumer on 6 cores and boxes every message, so it measures contention and GC as much as the queue. One idea to test: JCTools reads the consumer index on more offers than ours under constant "full". Check with JMH at 8 producers and `-prof perfasm` (Linux) before claiming anything. |
| 2026-12-24 | Build | No warnings | JCTools 4.0.7 prints `sun.misc.Unsafe::objectFieldOffset ... will be removed in a future release` on Java 25 | JCTools still uses `Unsafe` for field access. Our ring uses `VarHandle`, so it has no such warning. One more reason it is the default. |
| 2026-12-26 | M4 engine latency | p50 well under 100 µs | p50 733 µs, p99 1,997 µs; and p50 was *better* (145 µs) with one shard stalled | Quiet shards parked for 1 to 100 µs between messages. On Windows a 1 µs park takes about 1.2 ms (median, p99 2.1 ms). Swapping in a loop that never parks gave p50 9 µs and p99 68 µs, which confirmed it. The fix: a sender wakes a parked shard. Now p50 19 µs, p99 75 µs, and quiet shards still sleep. |
| 2026-12-26 | M5 journal | A record is durable about 5 ms after hand-over | p50 6.6 ms | 5 ms of waiting, plus about 1 ms because Windows wakes the thread late, plus 0.7 ms for the fsync. This is what a **power cut** can lose. Killing only the process loses less (3 ms at most), because the operating system still writes what it was already given. A shorter interval would fix it at the price of more fsyncs; Experiment 7 compares them. |
| 2026-12-27 | M6 recovery | Reading and decoding the journal takes most of the time | 26 to 30 s, of which more than 40% went into counting distinct payers | Replay used the live "read, then add" step, and nobody needed what it read. A profile showed it at once. Recovery now only adds: 14 to 16 s. |
| 2026-12-27 | M6 recovery | Every run takes about as long | 68.5 s once, 26 to 30 s in three other runs with the same code | Not explained. It was not garbage collection in the runs that were logged (1 s of pauses in total). The slow run was not logged. Watch for it in M12, on a quiet machine and with a cold file cache. |
| 2026-12-28 | Slowest answers | Something in the engine or the operating system takes 18 to 35 ms now and then (open since M4) | Garbage collection | The first run with a sender that also records its own lateness showed the *sender* being 14 ms late too, so the whole process was standing still. G1 paused it 25 times in 50 s, for up to 21.6 ms. ZGC, which does nearly all its work while the program runs, never paused it for more than 0.05 ms, and p99.9 from schedule fell from 15.1 to 1.5 ms. A maximum of 13.4 ms remains unexplained. M9 picks the collector for the server, M12 measures it. |
| 2026-12-28 | M6 recovery with realistic traffic | About 15 s, as with made-up requests | 31.7 s | Made-up traffic was too kind: few users, few rules and no payee with many payers. While *writing* that journal, a stack trace found the engine busy counting distinct payers of a big merchant. That counter gets more expensive the more payers a merchant has. Look at it in M12 at high rates. |
| 2026-12-28 | M9, 5,000/s over gRPC | A slow moment passes | Almost no answers any more, for the rest of the run | Every call that missed its deadline was tried three times. That tripled the load on a server that was already behind. The client now has a retry budget. |
| 2026-12-28 | Same, with the retry budget | Fixed | In one of 13 runs 31,006 of the last 35,000 requests got no answer, while Prahari itself needed 67 µs per decision | One gRPC connection means one network thread at each end. Thread samples showed the server's at 62% in normal running, so there was little room to catch up. Four connections fixed it. |
| 2026-12-28 | First 200 ms after a start | A warmed-up server answers in time | Up to 792 fallbacks, on requests whose shards *had* answered | Partly understood. The waiting threads were woken only by their own time limit. Giving the shard threads a higher priority ended it (0 fallbacks in 7 runs), so the shards or their wake-ups were losing the processor to the many threads that start with the first traffic. Java on Linux ignores thread priorities by default, so check there in M12. |
| 2026-12-28 | Garbage collector for the server | ZGC clearly better, as in entry 14 | No clear winner: G1 had the better p99.9, ZGC the shorter pauses | G1 stopped the server for 5 to 10 ms at a time, with 250 MB of live data. Its pauses grow with that amount, ZGC's do not. The server uses ZGC because a pause near 20 ms breaks the time limit for everybody at once. M12 decides again with a full day of counters. |
| 2026-12-29 | Experiment 10 | A back-test on its own core, at the lowest priority, hardly shows | Live p99 inside Prahari a fifth higher | Not measured in detail. No shard waited for a processor for long (no fallbacks, p50 only 4 µs higher), so the likely cause is what cores share: the last-level cache, memory bandwidth and the clock rate. Priority can't help with that; only doing less at a time can. |
| 2026-12-29 | First look at the commit delay in Grafana | p99 of 7 to 8 ms, because M5 measured a p50 of 6.6 ms | 10 ms | The metric was right and the graph was wrong. Of 11,043 values, 99 % are between 5 and 8 ms, but the buckets had edges only at 5 and 10 ms, and Prometheus spreads a bucket's values evenly over it. With more edges at 6, 7 and 8 ms the graph shows 8.0 ms. A percentile from a histogram is only as good as the edges near it. |
| 2026-12-29 | First runs above 5,000/s | Smooth | Single inserts of up to 145 ms, long enough to miss the time limit for everything in that shard | A counter table doubled its arrays when it was full and copied everything. Tables now grow by pages of 256 keys, and only small index maps are ever copied. |
| 2026-12-29 | Distinct payers of a big merchant (open since entry 13) | Cost grows a little with the number of payers | 106 µs per call with 9,000 payers, 350 times the price of a small one | Every read united 12 sets, one per bucket. Now each payer is stored once, with the newest bucket it paid in, and a running count per bucket: 43 to 75 ns for any number. |
| 2026-12-29 | NFR-3, answers after the limit (open since M4) | The engine is late somewhere | The operating system is | A bare 20 ms wait on this laptop ends more than 1 ms late in 4 to 5% of cases, up to 8 ms, with nothing else in the program. A request therefore now stops waiting at 90% of its limit and has the last 10% for writing the fallback. |
| 2026-12-29 | Sender lag | A spinning thread is always on time | Late by up to 30 ms, 92 times in 30 s, with most processors idle | Windows gave its processor to others. At the highest thread priority: 0 times. |
| 2026-12-29 | Comparing garbage collectors | One run each is enough to see the difference | The first comparison said G1, five alternating runs on a quiet machine said ZGC, clearly | One run is an anecdote (§1.4). The noise of the laptop was bigger than the effect. |
| 2026-12-29 | gRPC, several runs against one server | Every run alike | Each round worse than the one before | The answers of the last 10 minutes stay in the idempotency cache. After a few runs at 20,000/s they filled the heap. Every run now gets its own server. In production, 10 minutes at the highest expected rate must fit into the heap. |
| 2026-12-29 | Redis in Docker | Slower by one network round trip | Standing still for up to 1.5 s | Not Redis: Docker's small virtual machine ran out of memory because of the benchmark's own heap. Then another program that kept 4 processors busy did the same. Redis' own slow log told them apart. |
| 2026-12-29 | Our own probe | Reading the processor load costs nothing | The first call took up to 4 s on Windows, on the sender's thread, just when measuring began | Found because sender lag is part of every result. It now runs before the warm-up. |
| 2026-12-29 | Experiment 2 | Shards beat locks | Equal, and a plain concurrent map has 2.6 times the throughput | See Experiment 2. The design stays for the order of events, not for speed. |
| 2026-12-31 | NFR-5, a crash test that failed twice on a CI machine | A slow disk there | A real fault: after every start, Prahari answered before its journal could write | The oldest lost answers were about 300 ms old, and 300 ms is the shortest time that the test let a process live. That pointed at the start, and measuring confirmed it. The first record had to wait until a file was created and synced, by code that had never run before. On Linux with 4 processors the first sync came 74 to 168 ms after the first answer, and with 1 processor a kill lost up to 400 ms. The warm-up had left the journal out on purpose. Now it includes one, and the first file exists before the port opens: 22 early kills lost at most 4.5 ms, with 1 processor too. My first explanation, the disk, was wrong: a probe beside the test had measured 4.4 ms for its slowest flush. |

### 7.4 Target changes

NFR-1 and NFR-2 (and other first targets) may be revised after the first real measurement. Revising a target is fine. Revising it silently is not. Every change goes here with evidence.

| Requirement | Original target | New target | Date | Reason | Evidence (result folder) |
|---|---|---|---|---|---|
| NFR-1 | p99 ≤ 5 ms end-to-end at 5,000 req/s | (unchanged, met: 0.52 ms) | | | Entry 26 |
| NFR-2 | p99 ≤ 500 µs engine-only at 5,000 req/s | (unchanged, met: 70 µs) | | | Entry 25 |
| NFR-3 | No response after time limit + 1 ms | At most 1 in 10,000 responses after time limit + 1 ms | 2026-12-29 | An ordinary operating system does not promise when it wakes a thread. On the reference laptop a bare wait is more than 1 ms late in 4 to 5% of cases (§7.3), so "none" cannot be kept by any program that waits. | Entries 17 and 24 |
| NFR-8 | Recovery from a 24 h journal of 5M decisions < 60 s | (unchanged, met: 22 s) | | | Entry 27 |
| NFR-9 | Snapshot recovery ≥ 5x faster (V2) | (unchanged, met: about 25x) | | | Entry 31 |

---

## 8. Turning results into resume bullets, honestly

A resume line is a claim. It should survive the follow-up question "how did you measure that?". A good bullet says what was built, gives a measured number with its conditions, and names the method or the comparison.

**Good examples,** with the numbers of §7.2:

> Built a single-node, rule-based payment risk engine in Java 25 that answers over gRPC with a **p99 of 0.52 ms at 5,000 requests/s** on a 6-core laptop (open-loop load, HdrHistogram, median of 5 runs), with counters in memory at **half to a third of the median latency** of a Redis baseline.

> Made every past decision replayable from an append-only journal: **400,000 decisions replayed with 0 differences** on every build, and recovery from a day of 5 million decisions in **22 s**.

> Found and removed a 145 ms stall and a distinct count that slowed down 350 times for large merchants, using my own benchmarks; compared shards, locks and a concurrent map, and kept shards for replay, not for speed.

> Cut crash recovery from **24 s to under 1 s** with snapshots that are taken while decisions go on and hold up a message by at most 0.3 ms.

> Fed payment outcomes back from Kafka so that each counts **exactly once**, also when the process is killed in between: the journal, not Kafka, remembers where to go on. A decision knows an outcome about **9 ms (p99)** after it was sent, at 5,000 outcomes/s with Kafka on the same machine.

> Traced a crash test that failed only now and then to a real fault: right after a start, answers went out before the journal could write, so a kill at that moment lost all of them. After the fix, 40 kills lost at most the **last 3 ms**, half of them right after a start.

> Rehearsed 17 alerts by breaking the system on purpose, and found a frozen thread that monitoring showed as healthy while half of all payments skipped the rules.

Pick three or four. The first two say what it is, and the rest depends on the job.

Why they are good: the number has conditions (rate, hardware, method), the comparison is against a real alternative measured the same way, and "single-node" sets scope honestly. Every part can be backed by a result folder.

**A bad example:**

> Built an ultra-low-latency fraud detection platform handling 1M TPS with sub-millisecond latency and 99.9% fraud detection accuracy.

Why it's bad:
- "1M TPS" was never measured. The knee on a laptop is far lower, and an interviewer will ask.
- "Sub-millisecond latency" with no percentile could be an average, which hides the tail.
- "99.9% accuracy" on **simulated** fraud says only that the rules catch the patterns the simulator was written to produce. It says nothing about real fraud.
- "Platform" oversells a single-machine portfolio project. The [PRD](01-product-requirements.md#6-non-goals-things-we-deliberately-wont-do) says it's not production-grade; the resume should agree.

**Rule:** if a number on the resume can't be traced to a folder in `prahari-bench/results/`, delete it.

---

## Decisions made in this document

| ID | Decision | Why |
|---|---|---|
| D-1 | Benchmark scripts are bash. On Windows they run in WSL or Git Bash. Reference numbers come from one recorded machine. | One script language keeps `reproduce.sh` simple; NFR-14 portability is about running Prahari, not about the benchmark scripts. |
| D-2 | The load generator's client timeout is 1 s. A timed-out request is recorded as an error with latency 1 s, never dropped from the histogram. A run is invalid if sender lag p99.9 > 1 ms. | Dropping slow requests would be a form of coordinated omission. The sender-lag check keeps the load generator from becoming the bottleneck unnoticed. |
| D-3 | The Redis baseline uses one Lua script per key and sends all scripts of a request in one round trip. All counters of a key are packed into one value, so a script needs one `GET` and one `SET`; only distinct payers use a sorted set. *Changed in M12, before: one Redis key per bucket, which would have needed 12 reads per counter.* | Gives the same atomic read-then-add semantics as Prahari, so the comparison is fair, and uses Redis at its best (one round trip). |
| D-4 | FR-43's "not noticeably" means live p99 rises by no more than 10% while a 24-hour back-test runs at 5,000 req/s. | FR-43 needs a number to be testable. 10% is small enough that a caller wouldn't feel it. |
| D-5 | "Stop increasing the rate" rule for finding the knee: p99 above 10x its 1,000 req/s value, or fallbacks above 0.1%. | Gives every run the same stopping rule, so knees are comparable across experiments. |
| D-6 | Every macro configuration: 8 s warm-up, 12 s measured, in fresh JVMs that start with a day of counters; 5 runs for headline numbers, at least 3 for comparisons; results reported as the median of runs with min–max spread. *Changed in M12, before: 60 s and 120 s.* | Fixed rules prevent picking the best run. Latency is steady after about 2 s (§1.3), and many short runs that take turns show more about noise than one long one. |
