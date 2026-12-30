# ADR-002: Counters live in process memory

Status: Accepted | Date: 2026-12-24 | Deciders: Aira Jena

## Context

Almost every rule looks at **counters**: "payments by this user in the last hour", "different payers to this payee in the last hour". A single decision reads and updates 2 to 4 counter keys (user, device, payee, user→payee pair).

So counter access sits directly on the request path. Whatever it costs, every payment pays it: any time spent fetching counters adds directly to payment latency. Our end-to-end target is p99 ≤ 5 ms, and engine-only p99 ≤ 500 µs (NFR-1, NFR-2).

The forces:

- **Speed:** each counter step should take microseconds, not a network round trip.
- **Atomic read-and-add:** we need "give me the value, then add this event" as one step ([ADR-006](ADR-006-attempt-counters.md)).
- **Survive restarts:** counters must come back after a crash (FR-44).
- **Fit on one machine:** Prahari is single-machine by design ([PRD](../01-product-requirements.md) non-goals).

## Options considered

| Option | Pros | Cons |
|---|---|---|
| **In process memory** (primitive hash maps inside each shard) | No network trip: a counter step is a few memory reads and writes. Full control over the data layout (pre-allocated arrays, no allocation). Read-and-add is atomic for free under a single owner thread ([ADR-003](ADR-003-single-owner-shards.md)). Nothing extra to run. | Lost on crash, so we must rebuild it from the journal. Limited to one machine's memory. Other processes can't share it. |
| Redis | Very common choice. Fast for a remote store. Survives an app restart. Several app instances can share it. | Every counter step is a network round trip, and one decision needs several. Atomic read-and-add across 12 buckets needs a Lua script or a transaction. One more system to run. |
| A distributed database | Durable and scales across many machines. Right for a company-wide counter service. | Network trip per read. Heavy to run on a laptop. Built for a scale we don't have. |
| PostgreSQL table | Already in the stack. Durable. Easy to query. | Disk-backed writes on every request. Popular keys become row-lock hot spots. Far too slow for thousands of updates per second at sub-millisecond latency. |

## Decision

Keep all counters **in the Prahari process's memory**, inside the shards. Rebuild them on startup by replaying the last 24 hours of journal (FR-44). Postgres only stores slow-changing data (rules, profiles, back-test results).

Redis is still used, but only as a **benchmark baseline**, so we can show the cost of the network trip with real numbers.

## Consequences

**Good**
- The fastest possible counter access: no network, no serialization.
- We control memory layout, which makes the allocation-free hot path possible (NFR-7).
- One fewer system on the request path that can fail or slow down.

**Bad**
- **State is lost on a crash.** Recovery replays the journal, which takes time (target under 60 s, NFR-8). Snapshots shorten this (FR-45, since M14).
- **Bounded by one machine's RAM.** We must keep memory under 2 GB at 200,000 active users (NFR-6). Eviction of idle keys (FR-20) and keeping only needed counters (FR-19) are required, not optional.
- **Can't share across instances.** A second Prahari process would have its own counters. How a multi-machine version would work is in the [multi-node design](../14-multi-node-design.md), not built.
- The startup port opens only after recovery, so a restart means a short period of no decisions (callers use their own fallback).

**What we must now do**
- Benchmark: in-memory counters vs a Redis baseline doing the same read-and-add, at the same request rate. Chart p50/p99/p99.9 ([benchmark plan](../09-benchmark-plan.md)).
- Memory test at 200,000 active users (NFR-6).
- Recovery test: counters after restart match counters before the crash (FR-41, FR-44).

## How we'll know if this was wrong

- If the Redis baseline's end-to-end p99 is within about 20% of ours at 5,000 requests/second, the speed gain isn't worth losing durability. Revisit.
- If heap use goes over 2 GB at 200,000 active users even after eviction, memory is the wrong home for this much state. Revisit.
- If recovery can't meet 60 s even with V2 snapshots, revisit.

## What the measurements said (M12)

Counters in memory are two to three times as fast as the Redis baseline in the median (70 against 224 µs at 5,000 requests/second), with both inside the same Linux virtual machine. The tail could not be compared fairly there ([benchmark plan, Experiment 1](../09-benchmark-plan.md#experiment-1-in-memory-sharded-counters-vs-redis)). Memory stays at about 710 MB with 200,000 users, and recovery takes 22 s. None of the three conditions above came true.

On a real Linux server a Redis version might meet the 5 ms target too; that was not measured. In memory also means one system fewer that can fail on the way of a payment.

## Interview angle

- **"Why not just use Redis like everyone else?"** One decision touches up to 4 counter keys. Each Redis call is a network round trip, which would dominate a 500 µs engine budget. In memory, a counter step is a few memory accesses. I keep a Redis baseline in the benchmarks to show the difference with numbers.
- **"What happens when the process crashes?"** Counters are rebuilt from the journal before the decision port opens. We may lose the last ~5 ms of events ([ADR-005](ADR-005-journal-group-commit.md)), so counters can be very slightly low. That's acceptable for risk signals.
- **"Large systems keep counters in a distributed database. Why is yours different?"** A shared counter service for many products and many machines needs durability and scale more than anything else. I have one machine and want to show the latency end of the tradeoff. The multi-node doc explains how I'd change this at larger scale.

## Related

- [Design doc](../03-design-doc.md) §6 (sharding, "Why not Redis?"), §7 (counters), §13 (crash recovery)
- FR-14 to FR-21, FR-44, NFR-6, NFR-7, NFR-8 in the [requirements spec](../02-requirements-spec.md)
- [ADR-003](ADR-003-single-owner-shards.md), [ADR-005](ADR-005-journal-group-commit.md), [ADR-010](ADR-010-twelve-bucket-windows.md)
- [Glossary](../glossary.md): counter, shard, snapshot, recompute
