# ADR-014: A backfill adds what is missing, instead of finding a border

Status: Accepted | Date: 2026-12-30 | Deciders: Aira Jena

## Context

A new rule can need a counter that nobody has kept until now. It starts at zero, and a window of 24 hours needs 24 hours until it is right. The journal has the events of that time, so a job can count them and add the result (FR-37).

The hard part is that payments go on. Every event must be counted once: by the job or by the shard, never by both and never by neither. A shard must not wait for the job either.

The design first said: note for each shard at which event it began to keep the counter, and let the job count everything before that border.

## Options considered

| Option | Pros | Cons |
|---|---|---|
| Stop payments while the job runs | Trivially right. | Seconds without answers. Not acceptable. |
| Count up to a border per shard | Each event is counted once, by one side. | Many borders: a counter can be dropped by one publish and come back with the next, and an interrupted job has filled some keys and not others. All of it needs state that can be wrong. |
| Keep two counters and switch when the new one is right | The live counter is never touched. | Twice the memory. Two counters for one name in every rule, snapshot and replay. |
| **Count twice and add the difference** | No border and no state. Repeating it does nothing. | The job counts everything twice. |

## Decision

The job reads the journal once and builds each counter twice: once as if it had always been kept, and once as the shards really kept it. It knows the second one, because the journal says which rule set was active for each event, and it has the results of earlier backfills. It sends the difference to the shards.

**What it sends is an ordinary shard event**, with a `shardSeq` and a journal record that holds the values themselves.

## Consequences

**Good**
- Late starts, dropped counters and interrupted jobs are not special cases. They only change the difference.
- Running a backfill again is harmless.
- Recovery, snapshots and replay repeat it like a payment ([ADR-007](ADR-007-per-shard-sequence.md)).

**Bad**
- The counting is done twice. It is a background job, and it rests three quarters of the time like a back-test.
- The journal must still have the whole window. If files are gone, the job says so and the counter stays too low.
- Records that hold values are bigger than a note "backfilled up to here".

**What we must now do**
- Compare, in simulated runs with random crashes, every counter after a backfill with one that was kept from the beginning.

## How we'll know if this was wrong

- If windows of weeks are ever added, reading the whole journal twice per new rule becomes too slow.

## Interview angle

- **"How do you fill a new counter while traffic goes on?"** Don't look for the moment when it began. Compute what it should be and what it is, and add the difference.
- **"What if the job dies half-way?"** What it had sent is in the journal. The next run finds a smaller difference.
- **"What about payments that arrive while the job counts?"** The shards count them already, in both versions of the counter. They cancel out.

## Related

- [Design doc](../03-design-doc.md) §14.4, [data and storage](../06-data-and-storage.md) §3.7
- FR-37 in the [requirements spec](../02-requirements-spec.md)
- [ADR-007](ADR-007-per-shard-sequence.md), [ADR-013](ADR-013-split-payees-exchange-sums.md)
