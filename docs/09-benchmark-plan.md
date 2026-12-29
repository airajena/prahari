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
4. **Check the sender.** We also record **sender lag** = actual send time − intended send time. If sender lag p99.9 is above 1 ms, the load generator was the bottleneck. The run is marked invalid (too pessimistic) and re-run with more sender threads or on another machine.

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
- **Macro-benchmarks** run at the target rate for **60 seconds of warm-up** that is thrown away, then measure for **120 seconds**.
- Fix the heap size (`-Xms` = `-Xmx`) and use `-XX:+AlwaysPreTouch` so the JVM touches all heap memory at startup instead of paying page faults during measurement.
- We report warm-up separately once (a "latency over time" chart for the first 60 s), because a cold start *is* interesting for crash recovery, it just isn't steady state.

### 1.4 Multiple runs and variance

One run is an anecdote. Every configuration runs **5 times**, each in a fresh JVM. We report the median, and the spread (min to max) of each percentile.

If the spread of p99 across runs is more than 20% of the median, something is noisy. Find it before trusting the number. Common causes on a laptop:
- **Thermal throttling:** the CPU slows down when hot. Keep the laptop plugged in, on a hard surface, with the "best performance" power mode.
- **Other programs:** browsers, IDE indexing, antivirus scans, OneDrive sync. Close them.
- **The load generator on the same machine** competes with the shards for CPU ([design doc §17](03-design-doc.md#17-risks-and-open-questions)). Use a second machine when possible, and always record which setup was used.

### 1.5 Record everything, script everything

Every number must be reproducible by someone else (NFR-12). Each result folder contains:

| File | Contents |
|---|---|
| `env.txt` | CPU model, core count, RAM, OS and version, JDK vendor and exact version, all JVM flags, GC, heap size, commit hash and whether the working tree had uncommitted changes, date, power mode, whether the load generator ran on the same machine. |
| `config.yaml` | Prahari config (shard count, queue type, time limit, group-commit interval), rule set version, simulator seed and rate. |
| `reproduce.sh` | One command that re-runs exactly this experiment. |
| `*.hlog` | Raw HdrHistogram logs. |
| `summary.md` | The result table (§6 format). |
| `gc.log`, `*.jfr` | GC log and JFR recording when collected. |

`env.txt` is written by a script (`prahari-bench/scripts/capture-env.sh`), not by hand, so it's never forgotten. Scripts are bash. On Windows, run them in WSL or Git Bash (D-1).

**Folder layout:**

```
prahari-bench/results/
└── 2027-03-14-exp01-redis-baseline/
    ├── env.txt
    ├── config.yaml
    ├── reproduce.sh
    ├── run1.hlog … run5.hlog
    ├── summary.md
    └── charts/
```

---

## 2. Micro-benchmarks (JMH)

**JMH** (Java Microbenchmark Harness) is the standard tool for timing small pieces of Java code correctly. It handles warm-up, runs each benchmark in separate JVMs (**forks**, because JIT decisions differ from one JVM to another), and protects against two classic traps:
- **Dead-code elimination:** if a result is never used, the JIT may delete the code being timed. Always return results or pass them to JMH's `Blackhole`.
- **Constant folding:** if inputs are constants, the JIT may compute the answer once at compile time. Keep inputs in a JMH `@State` object.

**Default settings:** `@Fork(3)`, `@Warmup(iterations = 5, time = 2s)`, `@Measurement(iterations = 10, time = 2s)`. Run with `-prof gc` to get **bytes allocated per operation** (`gc.alloc.rate.norm`). For the counter benchmarks this must be about 0, which cross-checks NFR-7 from a second angle (the main check is [test TS-10](08-test-plan.md#49-ts-10-hot-path-allocation-nfr-7)).

| Benchmark | What it measures | Variants | Notes |
|---|---|---|---|
| **Counter read+update** | One "read then add" on one key | 1 window vs all 3 windows; key in a small map (fits in CPU cache) vs 200,000 keys (cache misses) | The large map is the realistic one. |
| **Distinct counter** | Add a payer and read the distinct count | Set of 10, 1,000 and 9,999 values; saturated | Shows how cost grows with set size. |
| **Rule evaluation** | Evaluate compiled rules on ready-made facts | One simple rule (`amount > X`) vs one complex rule (8 conditions, counters, profile fields) vs the full standard rule set | Compare with the test-only tree-walking interpreter, to show what compiling buys. |
| **Compiler** | Parse + type-check + compile | 1 rule; a 200-rule set | This runs on publish, not per request, but it decides how fast hot swap can be. |
| **Journal encode** | Turn one decision record into bytes, including CRC32C | Typical record; record with many facts | Done on the journal writer thread. |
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

**Each point:** 60 s warm-up + 120 s measured, 5 runs, standard rule set, simulator in its default population (200,000 users), fixed seed.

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
| **Setup** | A `RedisCounterStore` that implements the same counter interface. Each bucket is a Redis key (for example `cnt:USER:U123:1h:<bucketNumber>`) with an `EXPIRE` set to the window length. To keep the **same semantics** as Prahari's atomic read-then-add, one Lua script per key reads the 12 buckets and increments the current one (`INCRBY` + `EXPIRE`) in one step; scripts for all keys in a request are pipelined in one round trip (D-3). Redis runs in Docker from the project's Docker Compose file. Same traffic, same rules. |
| **Metric** | p50/p99/p99.9/max per decision; throughput knee for each store. |
| **Chart** | Latency vs throughput, two lines per percentile (in-memory vs Redis). |
| **Fairness notes** | Docker on Windows and macOS runs inside a virtual machine, which adds network overhead and makes Redis look slower than on Linux. Record this in `env.txt`, and if possible also run once with Redis native on Linux. Also say clearly what Redis gives that Prahari doesn't: state shared between many machines and survival of an engine crash. This is a tradeoff, not a knockout ([ADR-002](adr/ADR-002-in-memory-counters.md)). |

### Experiment 2: single-owner shards vs locks vs ConcurrentHashMap + atomics

| | |
|---|---|
| **Hypothesis** | At low rates all three are similar. As threads and rate grow, the lock-based map's p99 rises sharply because threads wait for each other. `ConcurrentHashMap` + atomics stays fast but loses something important: there is no per-shard order of events, so exact recompute (FR-41) no longer works. Single-owner shards keep both speed and determinism. |
| **Setup** | Three counter-store versions behind the same interface: (a) single-owner shards (the design); (b) one `HashMap` per stripe guarded by a `ReentrantLock` (16 stripes); (c) `ConcurrentHashMap` with per-key `compute` for read-then-add. Request threads: 8, 32, 128. Rates: 1k, 5k, 10k, 20k. |
| **Metric** | p99, p99.9; throughput knee; and a determinism column: does the [TS-04](08-test-plan.md#43-ts-04-determinism-fr-40-fr-41-nfr-4) recompute check pass (yes/no)? |
| **Chart** | p99 vs request-thread count, one line per version. A small table for the determinism column. |

### Experiment 3: queue implementations

| | |
|---|---|
| **Hypothesis** | `ArrayBlockingQueue` is slowest because it uses one lock for both ends. JCTools `MpscArrayQueue` is fastest. Our hand-written MPSC lands close to JCTools if it's correct. |
| **Setup** | Swap the shard queue type in config. Producers: 1, 4, 16, 64. Plus the JMH queue handoff benchmark (§2). Only queues that pass [TS-09](08-test-plan.md#48-ts-09-queue-implementations) are measured. |
| **Metric** | Handoff latency percentiles (JMH); engine p99 at 5k and 20k req/s. |
| **Chart** | Bar chart of handoff p99 per queue per producer count; latency vs throughput with one line per queue. |
| **Outcome** | The fastest *correct* queue becomes the default ([design doc §5](03-design-doc.md#5-threading-model)). |
| **Interim result (M2, micro only)** | Hypothesis half right. `ArrayBlockingQueue` is clearly slowest. Our ring and JCTools are tied within error, so "JCTools is fastest" was not confirmed. Our ring is the default; see §7.2 entries 2–3. Handoff percentiles (`SampleTime`) and the engine-level runs come with M12. |

### Experiment 4: G1 vs Generational ZGC

| | |
|---|---|
| **Hypothesis** | G1 (the default collector) gives slightly better throughput. ZGC gives a lower p99.9 and max, because its pauses are very short. Because the shard hot path allocates nothing, the difference may be smaller than people expect. |
| **Setup** | `-XX:+UseG1GC` vs `-XX:+UseZGC` (in Java 25, ZGC is generational). Same heap size. End-to-end level, at 5k and at the knee rate. GC logging on (§5). |
| **Metric** | p99, p99.9, max; GC pause times and counts from the GC log; CPU use; allocation rate. |
| **Chart** | Percentile distribution, one line per GC. Table of pause stats. |

### Experiment 5: shard count scaling

| | |
|---|---|
| **Hypothesis** | Throughput grows with shards up to about the number of free CPU cores, then flattens or drops, because shards compete with request threads and the load generator. |
| **Setup** | Shard count 1, 2, 4, 8. Record the core count. Rates up to the knee. |
| **Metric** | Knee throughput and p99 at 5k for each count. |
| **Chart** | Knee throughput vs shard count (with the "perfect scaling" line for comparison); p99 vs shard count. |

### Experiment 6: latency during a rule-set publish storm

| | |
|---|---|
| **Hypothesis** | Publishing is cheap for the request path (one `AtomicReference` swap), so p99 barely changes. Compiling uses some CPU on the admin thread, which may show up slightly at high publish rates. |
| **Setup** | 5k req/s. Publish a new rule set every 1 s, every 100 ms, and every 10 ms, compared with no publishes. Run the [TS-05](08-test-plan.md#44-ts-05-rule-set-and-profile-hot-swap-fr-5-fr-10-fr-23-fr-34) "no mix" check on the journal afterwards, so the benchmark also proves correctness under load. |
| **Metric** | p99, p99.9 vs publish rate; compile time per publish; number of mixed decisions (must be 0). |
| **Chart** | Latency over time with publish moments marked; bar chart of p99 per publish rate. |

### Experiment 7: journal group-commit interval and fsync cost

| | |
|---|---|
| **Hypothesis** | Because the response doesn't wait for fsync, decision latency barely changes between 1 ms, 5 ms and 20 ms intervals. What changes is the number of fsyncs per second and the amount of data at risk in a crash (NFR-5). "fsync every record" would be far slower in journal throughput and would cause the writer to fall behind. |
| **Setup** | Group-commit interval 1 ms, 5 ms (default), 20 ms, plus "fsync every record" as the extreme. 5k and 20k req/s. Record the disk type (NVMe or SATA SSD) and file system. |
| **Metric** | Decision p99; fsync latency histogram (time each fsync call); fsyncs per second; **journal lag** (records waiting in the writer queue); data at risk = interval × rate. |
| **Chart** | Table per interval; fsync latency distribution; journal lag over time. |
| **Note** | fsync speed differs a lot between operating systems and disks. Some laptop disks also cache writes in a way that makes fsync look faster than it really is. Report what was measured and on what. |

### Experiment 8: shard by key hash vs co-locating by user ID

| | |
|---|---|
| **Hypothesis** | Putting `user` and `pair` keys on the user's shard ([design doc §17](03-design-doc.md#17-risks-and-open-questions)) cuts shards touched per request from about 4 to about 3, which lowers p99 from scatter-gather. Device keys stay on their own shard by device ID, because device rules count across users. The risk is uneven load if some users are very active. |
| **Setup** | Two routing modes: by key hash (the design), and by user ID for `user` and `pair` keys (payee and device keys still by hash). Same traffic. |
| **Metric** | Average shards touched per request; p50/p99; per-shard share of events (load balance); max queue depth per shard. |
| **Chart** | p99 per mode; bar chart of events per shard per mode. |
| **Outcome** | If co-location wins clearly, write an ADR and update the design doc. |

### Experiment 9: V1 full replay vs V2 snapshot recovery

| | |
|---|---|
| **Hypothesis** | Full replay time grows in a straight line with journal size. Snapshot recovery stays roughly constant, since it replays at most 5 minutes of journal after the latest snapshot. Target: at least 5x faster (NFR-9). Full replay of a 24-hour journal of 5 million decisions must finish under 60 s (NFR-8). |
| **Setup** | Journals of 6, 12 and 24 hours at the NFR-8 pace (5 million decisions per 24 hours, about 58 req/s), generated in fast-forward mode ([simulator spec](10-simulator-spec.md#3-run-modes)). Measure from process start to "decision port open". Also one 24-hour journal at 1,000 req/s (about 86 million decisions) to show why snapshots are needed at high rates. V2: same journals with snapshots every 5 minutes. Also measure the snapshot pause: p99 during a live run while snapshots are taken. |
| **Metric** | Recovery time (seconds); replay rate (events/s); live p99 with and without snapshot pauses. |
| **Chart** | Recovery time vs journal hours, one line per method. |

### Experiment 10: back-test impact on live latency

| | |
|---|---|
| **Hypothesis** | A back-test running on its own low-priority thread, with its own private counters, raises live p99 only a little. On a laptop with few cores it will compete for CPU. |
| **Setup** | Live traffic at 5k req/s. Start a back-test over 24 hours of journal. Compare with no back-test. If impact is too high, retest with the back-test limited (for example a rate limit on replay speed). Note: Java thread priority is only a hint, and on Linux it often does nothing, so don't rely on it alone. |
| **Metric** | Live p99 and p99.9 with and without the back-test; back-test speed (journal events replayed per second). |
| **Chart** | Latency over time with the back-test start and end marked. |
| **Pass rule** | FR-43 says "not noticeably". We define that as: live p99 rises by no more than 10% (D-4). |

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

Every experiment's `summary.md` uses this table. One row per configuration (median of 5 runs, with min–max range for p99).

```markdown
| Date | Commit | Experiment | Config | Level | Rate (req/s) | p50 | p99 (min–max) | p99.9 | max | Fallback % | Runs | Notes |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 2027-03-14 | a1b2c3d | exp01 | in-memory, 4 shards, ZGC | engine | 5,000 | … µs | … µs (…–…) | … µs | … µs | 0.00% | 5 | |
| 2027-03-14 | a1b2c3d | exp01 | redis, lua+pipeline | engine | 5,000 | … µs | … µs (…–…) | … µs | … µs | 0.00% | 5 | Redis in Docker (VM) |
```

**Charts to produce** (saved as PNG in `charts/`, made by a script from the `.hlog` files, never by hand):

1. Latency vs throughput, engine-only and end-to-end (§3.3).
2. Percentile distribution at 5,000 req/s (§3.3).
3. Latency over time, including warm-up (§3.3).
4. Fallback rate vs throughput (§3.3).
5. One chart per comparison experiment (§4, "Chart" row).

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

### 7.4 Target changes

NFR-1 and NFR-2 (and other first targets) may be revised after the first real measurement. Revising a target is fine. Revising it silently is not. Every change goes here with evidence.

| Requirement | Original target | New target | Date | Reason | Evidence (result folder) |
|---|---|---|---|---|---|
| NFR-1 | p99 ≤ 5 ms end-to-end at 5,000 req/s | (unchanged) | | | |
| NFR-2 | p99 ≤ 500 µs engine-only at 5,000 req/s | (unchanged) | | | |
| NFR-3 | No response after time limit + 1 ms | (unchanged, not met) | | | Entry 17 |
| NFR-8 | Recovery from a 24 h journal of 5M decisions < 60 s | (unchanged) | | | |
| NFR-9 | Snapshot recovery ≥ 5x faster (V2) | (unchanged) | | | |

---

## 8. Turning results into resume bullets, honestly

A resume line is a claim. It should survive the follow-up question "how did you measure that?". A good bullet says what was built, gives a measured number with its conditions, and names the method or the comparison.

**A good example** (fill in real numbers only after measuring):

> Built a single-node, rule-based payment risk engine in Java 25 with single-owner sharded in-memory counters; measured end-to-end gRPC p99 of **X ms at 5,000 req/s** on an 8-core laptop (HdrHistogram, open-model load, 5 runs), **Y× lower p99** than a Redis counter baseline under the same workload.

Why it's good: the number has conditions (rate, hardware, method), the comparison is against a real alternative measured the same way, and "single-node" sets scope honestly. Every part can be backed by a result folder.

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
| D-3 | The Redis baseline uses one Lua script per key (read 12 buckets + increment current bucket + set expiry) and pipelines all keys of a request in one round trip. | Gives the same atomic read-then-add semantics as Prahari, so the comparison is fair, and uses Redis at its best (one round trip). |
| D-4 | FR-43's "not noticeably" means live p99 rises by no more than 10% while a 24-hour back-test runs at 5,000 req/s. | FR-43 needs a number to be testable. 10% is small enough that a caller wouldn't feel it. |
| D-5 | "Stop increasing the rate" rule for finding the knee: p99 above 10x its 1,000 req/s value, or fallbacks above 0.1%. | Gives every run the same stopping rule, so knees are comparable across experiments. |
| D-6 | Every macro configuration: 60 s warm-up, 120 s measured, 5 runs in fresh JVMs; results reported as the median of runs with min–max spread. Spread above 20% triggers investigation. | Fixed rules prevent picking the best run. |
