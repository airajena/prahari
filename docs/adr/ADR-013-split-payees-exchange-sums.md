# ADR-013: The parts of a hot payee exchange sums; a payment asks only one

Status: Accepted | Date: 2026-12-30 | Deciders: Aira Jena

## Context

All payments to one payee go to one shard ([ADR-003](ADR-003-single-owner-shards.md)). If a giant merchant gets most of all payments, that shard has most of the work and the others wait. More shards do not help, because one key can't be on two of them.

The design first said: split a hot key into `k` sub-keys, write to one of them, and add up all of them when reading. That is the usual way for counters that are written often and read seldom.

Prahari is different: **every payment reads the payee's counters before it adds to them** ([ADR-006](ADR-006-attempt-counters.md)). Reading all sub-keys means a message to every shard, for every payment. Each shard would get as many messages as the one hot shard had before.

## Options considered

| Option | Pros | Cons |
|---|---|---|
| Write one part, read all parts | Exact at every moment. | Does not take load off any shard, and waits for the slowest of all shards. |
| **A payment uses one part; the parts exchange sums every 10 ms** | Each shard gets its share of the payments, plus a fixed small number of messages. A payment waits for no additional shard. | A part hears of the others' payments some 10 ms late. |
| Approximate: each part counts alone, and its values are multiplied by `k` | No exchange. | Wrong for small counts and uneven payers. A rule's threshold would mean something else. |
| A shared atomic counter for hot payees | Always current. | A second kind of counter next to the shards. Its order of updates is in no `shardSeq`, so replay would no longer be exact ([ADR-007](ADR-007-per-shard-sequence.md)). |

## Decision

- A payee named in the configuration has one part on every shard. The part a payment uses depends on the payer, so one payer always sees their own payments at once.
- A thread collects what each part counted and sends it to the other parts every 10 ms, as one sum per 5-second slice.
- **These messages are ordinary shard events.** They get a `shardSeq` and a journal record. Recovery and replay repeat them like payments.
- Distinct payers are not counted for a split payee. The counter reads as saturated.
- Splitting is configured by a person, not switched on by the detection.

## Consequences

**Good**
- The load of a hot payee is spread over all shards.
- No other part of the engine knows about splitting: not the rules, the snapshots or the recovery.
- The journal says when each part learned what, so a decision that did not yet know about a payment replays exactly.

**Bad**
- Counts of a split payee can be 10 ms old. A rule such as "more than 5 payments to this payee in a minute" makes no sense for a giant merchant anyway.
- After a crash, payments of the last milliseconds may be known to only one part.
- When a payee is split for the first time, its counters start empty, and it takes one window until they are full.
- Rules on distinct payers must say what to do with a saturated payee.

**What we must now do**
- Show with a load test that the hot shard gets less work, and say honestly at which load a hot payee is a problem at all.
- Keep split payees in the simulated runs, so that a change can't break their replay unnoticed.

## How we'll know if this was wrong

- If a rule needs exact counts for giant payees, the 10 ms are too long.
- If payees become hot so quickly that nobody can configure them in time, splitting must happen automatically, and the journal must record when.

## Interview angle

- **"How do you handle a hot key?"** First detect it, with a table of fixed size. Then spread it. The textbook way, write one and read all, does nothing when every write is also a read. So each part answers alone, and the parts tell each other their sums a hundred times per second.
- **"Isn't that eventually consistent?"** Yes, by about 10 ms, for the few payees that are named in the configuration. Everyone else stays exact.
- **"How can replay still be exact?"** What a part learns from the others is an event in the same order as its payments, and it is in the journal.
- **"Why not count distinct payers?"** Sets don't add up. A payee with this many payers is a big merchant, and the mule rules skip it on purpose.

## Related

- [Design doc](../03-design-doc.md) §14.2, [data and storage](../06-data-and-storage.md) §3.7
- FR-56, FR-57 in the [requirements spec](../02-requirements-spec.md)
- [ADR-003](ADR-003-single-owner-shards.md), [ADR-006](ADR-006-attempt-counters.md), [ADR-007](ADR-007-per-shard-sequence.md)
- [Glossary](../glossary.md): hot key, split payee, Space-Saving
