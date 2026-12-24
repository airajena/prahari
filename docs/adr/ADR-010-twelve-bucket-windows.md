# ADR-010: 12 buckets per counter window

Status: Accepted | Date: 2026-12-24 | Deciders: Aira Jena

## Context

A counter answers questions like "how many payments did this user make in the **last hour**?" The "last hour" slides forward all the time. We need a way to store recent activity so that:

- old activity falls out of the window automatically,
- reading the window is fast (it happens on every request),
- memory stays bounded and predictable (NFR-6: under 2 GB at 200,000 active users),
- the hot path allocates nothing (NFR-7),
- replaying the same events gives the same state (determinism, FR-41).

The standard trick is **buckets**: split each window into equal time slices, keep one total per slice, and add up the slices to read the window. When time moves on, the oldest slice is zeroed and reused. The question is: **how many buckets?** More buckets give a sharper window edge but cost more memory and more adding per read.

Windows: 1 minute, 1 hour, 24 hours (FR-16).

## Options considered

| Option | Pros | Cons |
|---|---|---|
| **12 buckets per window** (5 s / 5 min / 2 h) | Small and fixed: 12 `long`s = 96 bytes per window. Fast reads (add 12 numbers). Pre-allocated array, no allocation. Precision of 1/12 of the window is enough for fraud thresholds. | The window edge is fuzzy by up to one bucket. For 24 h, that's ±2 h. |
| Exact per-event timestamp lists | Perfectly precise windows. | Memory grows with traffic and has no fixed limit: a busy payee could hold 100,000 entries. Allocation as lists grow. Reads must scan or search. Expiring old events is per-event work. |
| 60 buckets per window (1 s / 1 min / 24 min) | 5x sharper edges. | 5x the memory (480 bytes per window). 5x the work per read. The extra precision rarely changes a fraud decision. |

### Memory vs precision, with simple arithmetic

Raw numbers only (8 bytes per `long`). Ignores map and object overhead, and the small "which bucket is newest" field per window.

| | 12 buckets (chosen) | 60 buckets | Exact timestamps |
|---|---|---|---|
| Precision: 1 min / 1 h / 24 h | 5 s / 5 min / 2 h | 1 s / 1 min / 24 min | exact |
| Bytes per window | 12 × 8 = **96** | 60 × 8 = 480 | 16 per event (timestamp + amount), no limit |
| One counter type, all 3 windows | 3 × 96 = 288 | 3 × 480 = 1,440 | depends on traffic |
| 200,000 users × 2 types (count, sum) × 3 windows | 200,000 × 6 × 96 ≈ **115 MB** | 200,000 × 6 × 480 ≈ 576 MB | unbounded |
| One busy payee with 100,000 events in 24 h | still 96 bytes per window | still 480 bytes per window | 100,000 × 16 = 1.6 MB for one key |
| Numbers added per window read | 12 | 60 | up to every event in the window |

Device, payee and pair keys add more on top of the user figures. At 12 buckets the total stays comfortably inside 2 GB. At 60 buckets, users alone already use over a quarter of it.

## Decision

Each counter window is a ring of **12 buckets**, stored in a pre-allocated `long` array:

| Window | Bucket size | Precision |
|---|---|---|
| 1 minute | 5 seconds | ±5 s |
| 1 hour | 5 minutes | ±5 min |
| 24 hours | 2 hours | ±2 h |

Buckets are chosen by the **event's recorded timestamp**, not the wall clock, so replay gives the same state (design doc §7).

Distinct counters use the same 12 buckets, but each bucket holds a small set of payer hashes, capped at 10,000 values per key (FR-21). For them, memory depends on how many different payers there are, not mainly on the bucket count.

## Consequences

**Good**
- Fixed, predictable memory per key. Easy to estimate and test.
- Reads are a handful of additions. No allocation.
- Deterministic, so recompute can match live values exactly.

**Bad**
- **Fuzzy window edges.** "Last 24 hours" can include activity up to about 2 hours older, or miss up to about 2 hours, depending on where "now" falls in the current bucket. Rule writers must know this. The [rule language spec](../04-rule-language-spec.md) should state it.
- **Tests must use the same definition.** The reference implementation for property tests (FR-16) must use the same bucket rules, or tests will "fail" on correct code.
- **Same bucket count for every window** is a simplification. The 24 h window is the coarsest. A future change could give it more buckets without touching the others.

**What we must now do**
- Property tests comparing bucket counters to a simple reference implementation with the same bucket semantics (FR-16).
- A memory test at 200,000 active users (NFR-6).
- A JMH benchmark of window read and update.

## How we'll know if this was wrong

- If simulator results show rules firing or missing because of the fuzzy edge (for example, a 24 h sum rule that changes its result for more than about 1% of matched requests when compared with an exact reference), increase buckets for that window. New ADR.
- If the memory test shows lots of headroom (well under 1 GB at 200,000 users), sharper windows become cheap enough to consider.

## Interview angle

- **"Why not store every event and get exact windows?"** Memory would grow with traffic and have no limit. A busy merchant alone could need megabytes. Buckets give fixed memory per key and fast reads.
- **"How precise is your 24-hour window?"** Plus or minus 2 hours: 1/12 of the window. For a fraud threshold like "₹50,000 in a day", that's fine. If a rule needed sharper edges, I'd give that window more buckets.
- **"How do you handle time moving forward?"** Buckets are picked by the event's own timestamp. When a newer event lands in a later bucket, stale buckets are zeroed and reused. No background timer, and replay gives the same result.

## Related

- [Design doc](../03-design-doc.md) §7 (counters in detail: windows and buckets, distinct counters, keys and memory)
- FR-16, FR-19, FR-20, FR-21, FR-41, NFR-6, NFR-7 in the [requirements spec](../02-requirements-spec.md)
- [ADR-002](ADR-002-in-memory-counters.md), [ADR-011](ADR-011-money-as-paise.md)
- [Glossary](../glossary.md): window, bucket, counter, distinct counter, deterministic
