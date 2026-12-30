# ADR-003: One owner thread per shard, with message passing

Status: Accepted | Date: 2026-12-24 | Deciders: Aira Jena

## Context

Thousands of requests per second arrive at the same time, each on its own thread. Many of them touch the same counters (for example, a popular payee). Counters are in memory ([ADR-002](ADR-002-in-memory-counters.md)), so we must decide **how threads share them safely**.

The forces:

- **Correctness:** "read the value, then add this event" must be atomic. No other event may sneak in between ([ADR-006](ADR-006-attempt-counters.md)).
- **Consistency across buckets:** a window is 12 buckets. A reader must never see a half-updated window.
- **Tail latency:** p99 matters more than average (NFR-1). Threads waiting on each other show up exactly there.
- **Exact replay:** we must be able to reconstruct the order in which events hit each counter ([ADR-007](ADR-007-per-shard-sequence.md)).
- **No allocation on the hot path** (NFR-7).

## Options considered

| Option | Pros | Cons |
|---|---|---|
| **One owner thread per shard, message passing** | No locks at all: only one thread ever touches a key. Read-and-add is atomic for free. Each shard has a natural event order, which makes exact replay possible. Easy to reason about: inside a shard, the code is single-threaded. | More moving parts: queues, scatter-gather, idle strategies. A message hop to another thread adds a little latency. One busy key overloads one shard (hot key, V2). Shard threads may spin and use CPU while idle. |
| Locks (one per key, or striped locks) | Simplest to write. Familiar to everyone. | Under contention, threads wait for each other, which hurts tail latency. Easy to get wrong (lock order, forgetting a lock). No single order of events per key that's cheap to record. |
| `ConcurrentHashMap` + atomics (`AtomicLong`, `LongAdder`) | Standard library. Fast for one number. | A window is 12 buckets plus a "current bucket" pointer. Atomics protect one number, not a group, so a read can see a half-rolled window. Read-then-add still needs extra coordination. Atomics create objects per key. |
| Shared lock-free reads (owner writes, any thread reads directly) | Reads skip the queue, so they're faster. | Readers can see a window mid-update (torn reads across buckets). Read-and-add stops being one step, which breaks [ADR-006](ADR-006-attempt-counters.md). Needs careful memory-ordering code, which is very easy to get subtly wrong. |

## Decision

Split all counters into **N shards** by hashing the key (`hash mod N`). **Each shard has exactly one owner thread.** Only that thread reads or writes the shard's data.

Request threads never touch counters directly. They send a message ("read these keys, then add this event") into the shard's bounded MPSC queue and wait for the reply. One decision usually scatters messages to 2 to 4 shards and gathers the replies.

Defaults: N = half the CPU cores, at least 2. Shard threads are platform threads that never block, do no I/O and take no locks ([ADR-012](ADR-012-virtual-threads-for-requests.md)).

## Consequences

**Good**
- No locks in the counter code, and no waiting on other request threads.
- Read-and-add is atomic without any special effort.
- Each shard applies events in one clear order, which we number (`shardSeq`). That's the basis of exact replay ([ADR-007](ADR-007-per-shard-sequence.md)).
- Shard code is single-threaded, so it's easy to unit test and compare against a simple reference implementation.

**Bad**
- **Every decision pays for a thread hand-off and a wait.** Scatter-gather across 4 shards could add noticeable latency. The design doc lists a fallback idea: shard by user ID, so user and pair keys share a shard while device and payee keys stay on their own (§17). Changing that would need a new ADR.
- **Hot keys.** One giant payee sends all its traffic to one shard. V2 adds detection and key splitting (FR-56, FR-57).
- **The queue is now critical code.** A bug in our own MPSC ring buffer would be subtle. We benchmark it against JCTools and `ArrayBlockingQueue`, and fall back to JCTools if in doubt (design doc §17).
- **Idle CPU use.** A quiet shard spins and yields for a few microseconds before it parks, which burns a little CPU for lower latency. While it is parked, the next sender has to wake it.
- **Full queue = shed load.** A full queue returns the fallback immediately (FR-9), so callers sometimes get a fallback instead of waiting.

**What we must now do**
- Build a **lock-based version** of the counter store and benchmark it against the shard design at several request rates. Chart p50/p99/p99.9 ([benchmark plan](../09-benchmark-plan.md)).
- Stress-test the queue implementations, and run property tests comparing shard counters to a simple single-threaded reference.

## How we'll know if this was wrong

- If the lock-based version's p99 is within about 10% of the shard design at 5,000 requests/second **and** at twice that rate, the extra complexity isn't paying for itself. Revisit.
- If scatter-gather makes up most of the engine-only latency (NFR-2) in profiling, revisit the key-to-shard layout.

## What the measurements said (M12)

The first condition above came true. At 5,000 and 20,000 requests/second the p99 of shards, locks and a concurrent map is the same within the noise. Flat out, 16 lock stripes are as fast as the shards, and the map is 2.6 times as fast ([benchmark plan, Experiment 2](../09-benchmark-plan.md#experiment-2-single-owner-shards-vs-locks-vs-concurrenthashmap--atomics)). So we looked at the decision again.

**It stays, but not for speed:**
- Exact replay needs one order of events per part of the counters. A shard has it by nature. The map does not have it at all.
- The counter code runs on one thread, so it can be tested step by step with a seed and compared with a simple reference.
- At 20,000 requests/second, four times the target, shards cost nothing that a caller could notice.

**What we would do differently:** stripes of locks that hand out a number while they hold the lock would replay just as exactly, with less code: no queue, no waking of threads. If this were built again, that version deserves to be tried first.

## Interview angle

- **"Why not just use locks?"** I expected locks to lose, built that version, and measured: no difference up to 20,000 requests/second. Shards stay because each one has a single order of events, which exact replay needs, and because its code is single-threaded and easy to test. Locks with a counter inside would be a fair second design.
- **"Isn't this just the actor model?"** Close. Each shard behaves like an actor that owns its state and processes messages one at a time. I use bounded queues and a tight loop instead of a framework, to control allocation and latency.
- **"What happens with a hot key?"** It overloads its shard. V1 sheds load when the queue fills. V2 detects heavy keys and splits count/sum counters across sub-keys. Distinct counters can't be split, so they saturate at a cap instead.
- **"What did you measure?"** Shard design vs locks vs a concurrent map vs Redis, plus three queue implementations. The numbers are in the [benchmark plan](../09-benchmark-plan.md) §4, including the ones that surprised me.

## Related

- [Design doc](../03-design-doc.md) §5 (threading model, queues), §6 (sharding), §7 ("read then add"), §14.2 (hot keys), §17 (risks)
- FR-9, FR-17, NFR-1, NFR-2, NFR-7 in the [requirements spec](../02-requirements-spec.md)
- [ADR-002](ADR-002-in-memory-counters.md), [ADR-006](ADR-006-attempt-counters.md), [ADR-007](ADR-007-per-shard-sequence.md), [ADR-012](ADR-012-virtual-threads-for-requests.md)
- [Glossary](../glossary.md): shard, owner thread, MPSC queue, scatter-gather, lock-free, hot key
