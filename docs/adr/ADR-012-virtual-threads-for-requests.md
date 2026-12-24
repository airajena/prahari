# ADR-012: Virtual threads for request handlers; platform threads for shards

Status: Accepted | Date: 2026-12-24 | Deciders: Aira Jena

## Context

Prahari has two kinds of work with opposite needs:

- **Request handlers** (one per decision) mostly **wait**: for shard replies, for the network. At 5,000 requests per second, hundreds can be waiting at once.
- **Shard owners** do steady **CPU work** in a tight loop. They must never block and should never be paused at a bad moment ([ADR-003](ADR-003-single-owner-shards.md)).

Java now has two kinds of threads:

- **Platform threads:** classic threads, one per operating-system thread. Each typically reserves a large stack (around 1 MB by default on common platforms). Hundreds are fine; tens of thousands are not.
- **Virtual threads:** lightweight threads managed by the JVM. When one waits, it's unmounted from its carrier OS thread, and another virtual thread runs. Very cheap to create and to block.

Writing the handler as simple step-by-step code ("send to shards, wait for replies, decide, reply") is much easier to read and debug than callbacks. The question is how to get that simplicity without wasting threads.

## Options considered

| Option | Pros | Cons |
|---|---|---|
| **Virtual threads for requests, platform threads for shards** | Simple blocking-style code for handlers. Waiting is cheap, so no pool size to tune. Shards keep dedicated OS threads for steady, predictable CPU work. | Virtual threads can still be "pinned" to their carrier in a few cases (for example, during native calls). Carrier threads compete with shard threads for CPU. Newer technology: fewer people have production experience with it. |
| Platform thread pool for requests | Familiar, well understood. Mature tooling. | Each waiting request holds a whole OS thread. The pool size must be tuned: too small and requests queue invisibly (which breaks the deadline), too large and memory and context switching grow. |
| Fully async callback chains (`CompletableFuture` chains or reactive style) | No thread is ever blocked. Very scalable. | Hard to read, write and debug. Stack traces become unhelpful. Deadlines, errors and cancellation are easy to get wrong. A bigger learning curve for little gain here. |

## Decision

- **Request handlers run on virtual threads**: one per gRPC request (grpc-java's executor set to a virtual-thread-per-task executor) and for Spring admin requests.
- **Shard owners run on dedicated platform threads**: N = half the CPU cores, at least 2. They never block, do no I/O, take no locks and don't log on the hot path.
- The **journal writer** and **back-test worker** are also platform threads (design doc §5).
- Handlers wait for shard replies with a timeout equal to the remaining deadline. Shards complete replies without blocking, which wakes the waiting virtual thread.

Java 25 matters here: JDK 24 fixed virtual threads getting pinned inside `synchronized` blocks (JEP 491). Before that, any library using `synchronized` while waiting could quietly tie up a carrier thread ([ADR-001](ADR-001-java-and-gradle.md)).

## Consequences

**Good**
- Handler code reads top to bottom, like the step list in design doc §3. Easy to test and debug.
- No request pool to size. Bursts of waiting requests are cheap.
- Shards get stable, dedicated threads, which keeps their latency predictable.

**Bad**
- **CPU competition.** By default the virtual-thread scheduler uses about as many carrier threads as there are CPU cores. Shards also want cores. On a laptop with a load generator running too, they all compete. We may need to limit carrier threads (the JDK has a setting for the scheduler's parallelism) or reduce shard count. This must be measured, not guessed.
- **Remaining pinning cases.** Some operations, like native calls, can still pin a virtual thread. We use JFR to check for pinning during load tests.
- **`ThreadLocal`-heavy libraries** can use more memory with many virtual threads. Watch heap use.
- **Hand-off cost.** Waking a virtual thread from a shard reply isn't free. It's part of the scatter-gather cost that the benchmarks measure.

**What we must now do**
- Benchmark virtual threads vs a fixed platform pool for request handling, at 5,000 requests/second and at overload. Chart p99 and p99.9 ([benchmark plan](../09-benchmark-plan.md)).
- Run load tests with JFR's virtual-thread pinning events enabled; expect zero on the request path.
- Try a few carrier-thread and shard-count combinations and record which is best on the reference laptop.

## How we'll know if this was wrong

- If a tuned platform thread pool beats virtual threads on p99 by more than about 10% at the target rate, switch, and write a new ADR.
- If JFR shows frequent pinning on the request path that we can't remove, revisit.

## Interview angle

- **"Why virtual threads for requests but not for shards?"** Requests mostly wait, and virtual threads make waiting cheap. Shards never wait. They spin through messages and need a stable core, so they get dedicated platform threads.
- **"What's pinning, and does it affect you?"** A pinned virtual thread can't let go of its OS thread while it waits. Before JDK 24, waiting inside `synchronized` caused it. Java 25 includes that fix (JEP 491). I still check for pinning with JFR during load tests.
- **"Why not reactive or async code?"** It would scale too, but the code is much harder to read and debug. Virtual threads give similar scalability with simple step-by-step code.

## Related

- [Design doc](../03-design-doc.md) §3 (one decision step by step), §5 (threading model)
- NFR-1, NFR-2, NFR-3 in the [requirements spec](../02-requirements-spec.md)
- [ADR-001](ADR-001-java-and-gradle.md), [ADR-003](ADR-003-single-owner-shards.md), [ADR-008](ADR-008-grpc-for-decisions.md)
- [Glossary](../glossary.md): thread, owner thread, JFR, latency
