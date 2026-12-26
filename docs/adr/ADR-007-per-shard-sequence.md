# ADR-007: Per-shard sequence numbers for exact replay

Status: Accepted | Date: 2026-12-24 | Deciders: Aira Jena

## Context

Back-testing asks: "What would this new rule have decided for last Tuesday's traffic?" To be honest, it must use the counter values each request **actually saw at that moment** (point-in-time correctness). Crash recovery has the same need: rebuilt counters must equal the live ones (FR-41, NFR-4).

So replay must apply events to each counter **in the same order they really happened**. The hard part is defining "the order" when thousands of requests run at once.

### The trap (design doc §8)

Requests **A** and **B** arrive microseconds apart. Both touch `payee:P9`, which lives on shard 3.

- A is stamped global sequence **100**. B is stamped **101**.
- But B's message happens to reach shard 3 **first**.
- So **B saw the count without A**, and **A saw the count with B**.

If replay goes in global-sequence order (A, then B), it computes: A sees the count without B, B sees it with A. That's the opposite of what really happened. **Replay quietly disagrees with reality**, and no error is raised. A back-test built on that is subtly wrong.

The global sequence number records when a request *arrived*. It does not record when its event was *applied* to each shard. Under concurrency, those orders differ.

## Options considered

| Option | Pros | Cons |
|---|---|---|
| **Per-shard sequence numbers** (each shard numbers the events it applies; the journal stores `(shardId, shardSeq)` for every shard a decision touched) | Records the true order in which each counter changed. Replay is exact, whatever the thread timing. Shards stay fully parallel. Costs one `long` increment per event and a few bytes per record. Shards can be replayed independently or in parallel. | Recompute is more complex: it must group events by shard and apply each shard's events in `shardSeq` order. Journal records carry a small list of pairs. |
| Global sequence order | Simple: one number per request, replay in file order. | **Wrong under concurrency**, as the A/B example shows. Gives silently incorrect back-tests. |
| A global lock, or a single sequencer thread that applies *all* counter updates in one order | Correct: one total order, and global sequence equals apply order. Simple replay. | Every decision in the system goes through one lock or one thread. That's the bottleneck: throughput is capped at what one core can do, and everyone queues behind everyone. Throws away the point of sharding ([ADR-003](ADR-003-single-owner-shards.md)). |

## Decision

- Each shard keeps a counter `shardSeq` that goes up by one for every event it applies.
- The shard returns its `shardSeq` in the reply to each read-and-add message.
- Each journal `DECISION` record stores the list of `(shardId, shardSeq)` pairs for the shards it touched (FR-38).
- **Recompute** replays each shard's events **in `shardSeq` order**. Global order is ignored for counters the live system kept.

Why this is enough: a key lives on exactly one shard, and its state depends only on the events applied to that shard, in that shard's order. Different shards share no keys, so their streams are independent.

The global sequence number still exists. It's used for idempotency, journal ordering, and for counters the live system never kept (a back-test's new counter is built in global order and labelled "recomputed (not live)", design doc §8).

## Consequences

**Good**
- Recompute reproduces the exact live counter values (FR-41), checked by a determinism test on every build.
- No global bottleneck: shards stay independent.
- Changing the shard count between runs still works. Each run is replayed with the shard count it had, then the finished counters move to the shards that own the keys now ([06 Data and storage](../06-data-and-storage.md) §3.10).

**Bad**
- **Journal file order is not shard order.** Records are written when decisions finish, which is roughly global order. Recompute needs a small per-shard reorder step to apply events in `shardSeq` order.
- **More to explain and test.** This is the subtlest part of the design.

**Gap filled here (smallest sensible choice):** the design doc doesn't say what recompute does if a shard's sequence has a hole. Holes can appear only if a record is lost in the crash window ([ADR-005](ADR-005-journal-group-commit.md)) or a record is corrupted. A late reply can't cause one: the record is written only after every accepted shard message has replied (design doc §11). The one exception is a shard thread that died: its waiting records are written with `shardSeq = -1`, which recompute flags ([07 Failure modes](../07-failure-modes.md) FM-SHD-1). We choose: recompute applies each shard's events in `shardSeq` order, **skips holes, and reports how many it skipped**. In normal runs (no crash) the determinism test must show **zero holes**. After a crash, a few holes near the end are expected and fine. An event of the same shard that comes after such a hole may have seen the lost one, so its values are marked "after a loss" and not expected to match.

**What we must now do**
- A determinism test that runs concurrent load, then recomputes and compares every recorded counter value with the live one (FR-41).
- A focused test that recreates the A/B race (force B to reach the shard first) and shows global-order replay fails while per-shard replay passes. This is a great demo for interviews.

**Result (M6, 2026-12-27):** both tests exist (`DeterminismTest`, `CounterReplayTest`). Over 400,000 decisions with up to 64 request threads, per-shard order gives 0 mismatches in 2.85 million counter values. Global order gives 335,796.

## How we'll know if this was wrong

- If the determinism test ever shows a mismatch with zero holes reported, the design or the code is wrong. Stop and fix before anything else.
- If the per-shard reorder step in recompute needs unbounded memory (records far out of order), revisit how and when records are written.

## Interview angle

- **"Why not just replay in the order requests arrived?"** Because arrival order isn't apply order. Two requests a few microseconds apart can reach a shard in either order. I can show a test where global-order replay gives the wrong counts.
- **"Why not one lock or one thread for everything?"** That gives a single correct order, but everything queues behind one core. Per-shard numbering gives the same correctness while shards keep running in parallel.
- **"How is this related to other systems?"** It's the same idea as a log per partition: order is only guaranteed, and only needed, within a partition. Keys never cross shards, so a total order across shards isn't needed.

## Related

- [Design doc](../03-design-doc.md) §8 (exact replay: the per-shard sequence trick), §9 (journal), §11 (late replies), §13 (recovery)
- FR-38, FR-40, FR-41, FR-42, NFR-4 in the [requirements spec](../02-requirements-spec.md)
- [ADR-003](ADR-003-single-owner-shards.md), [ADR-005](ADR-005-journal-group-commit.md), [ADR-006](ADR-006-attempt-counters.md)
- [Glossary](../glossary.md): sequence number, deterministic, point-in-time correct, replay, recompute, back-testing
