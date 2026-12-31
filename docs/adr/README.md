# Architecture Decision Records (ADRs)

> **What is this folder?**
> One short file per important design decision in Prahari. Each file says what we chose, what we rejected, and why.
> If someone asks "why did you build it this way?", the answer is in here.

---

## What an ADR is

An **Architecture Decision Record** is a short note that captures one decision: "we chose X over Y because Z".

The idea is widely credited to Michael Nygard. His format is small on purpose: a title, a status, the context (what problem forced the decision), the decision itself, and its consequences (what gets better, what gets worse). Many teams add a list of the options they considered. We do too.

Why bother?

- **Memory fades.** Six months from now you won't remember why you didn't use Redis. The ADR will.
- **New people ask the same questions.** An ADR answers them once.
- **It forces honesty.** Writing down the downsides of your own choice makes you check that the choice is still worth it.
- **Interviews.** Every ADR is a ready-made answer to "what alternatives did you consider?"

An ADR is **not** a design doc. The [design doc](../03-design-doc.md) explains how the whole system works. An ADR zooms in on one choice, and it stays small (about 1–2 pages).

## When to write one

Write an ADR when a decision is:

- **Hard to reverse.** Changing it later would mean rewriting a lot of code (for example, the concurrency model).
- **Surprising.** A reasonable engineer might expect a different choice (for example, not using Redis for counters).
- **Argued about.** If you went back and forth between two options, write down why one won.
- **A tradeoff with a real cost.** If you accepted a downside on purpose (for example, losing up to 5 ms of journal on a crash), record it.

Don't write one for small, easy-to-change choices like a variable name or a log format.

## How to change a decision (superseding)

**Never edit the decision in an old ADR.** The history of decisions is part of the value. If you change your mind:

1. Write a **new** ADR with the next number (for example ADR-013). Explain what changed: a benchmark result, a new requirement, a bug you found.
2. In the new ADR, say "Supersedes ADR-0xx".
3. In the old ADR, change only the status line to `Status: Superseded by ADR-013`. Leave everything else as it was.
4. Update the index table below.

Fixing a typo or a broken link in an old ADR is fine. Changing what it decided is not.

**Statuses we use:**

| Status | Meaning |
|---|---|
| Proposed | Written, not yet agreed. |
| Accepted | This is what we're doing. |
| Deprecated | No longer relevant (for example, the feature was removed), but not replaced. |
| Superseded by ADR-0xx | Replaced by a newer decision. |

## The template

Copy this when writing a new ADR.

```markdown
# ADR-0xx: <short title of the decision>

Status: Proposed | Date: YYYY-MM-DD | Deciders: <names>

## Context
The problem and the forces at play, in plain English. What makes this hard?

## Options considered
| Option | Pros | Cons |
|---|---|---|
| A | ... | ... |
| B | ... | ... |

## Decision
What we chose, in one or two sentences, then any important details.

## Consequences
Good: what gets better.
Bad: what gets worse, honestly.
What we must now do: for example, a benchmark or test that proves the choice.

## How we'll know if this was wrong
A measurable trigger that would make us revisit this decision.

## Interview angle
2–4 questions an interviewer is likely to ask, with short, honest answers.

## Related
Links to design doc sections, requirement IDs and other ADRs.
```

## Index

| ADR | Decision | Status |
|---|---|---|
| [ADR-001](ADR-001-java-and-gradle.md) | Java 25 LTS and Gradle (Kotlin DSL), multi-module | Accepted |
| [ADR-002](ADR-002-in-memory-counters.md) | Counters live in process memory | Accepted |
| [ADR-003](ADR-003-single-owner-shards.md) | One owner thread per shard, message passing | Accepted |
| [ADR-004](ADR-004-own-rule-language.md) | Our own small rule language, compiled to a lambda tree | Accepted |
| [ADR-005](ADR-005-journal-group-commit.md) | Local journal files with group commit; responses don't wait for fsync | Accepted |
| [ADR-006](ADR-006-attempt-counters.md) | Counters count attempts; read-and-add is one atomic step | Accepted |
| [ADR-007](ADR-007-per-shard-sequence.md) | Per-shard sequence numbers for exact replay | Accepted |
| [ADR-008](ADR-008-grpc-for-decisions.md) | gRPC for decisions; Spring Boot only for admin | Accepted |
| [ADR-009](ADR-009-rules-only-no-flink.md) | Rules only: no ML, no Flink or Kafka Streams | Accepted |
| [ADR-010](ADR-010-twelve-bucket-windows.md) | 12 buckets per counter window | Accepted |
| [ADR-011](ADR-011-money-as-paise.md) | Money as `long` paise | Accepted |
| [ADR-012](ADR-012-virtual-threads-for-requests.md) | Virtual threads for requests; platform threads for shards | Accepted |
| [ADR-013](ADR-013-split-payees-exchange-sums.md) | The parts of a hot payee exchange sums; a payment asks only one | Accepted |
| [ADR-014](ADR-014-backfill-adds-what-is-missing.md) | A backfill adds the difference between what a counter should be and what it is | Accepted |

Unfamiliar words? See the [glossary](../glossary.md).
