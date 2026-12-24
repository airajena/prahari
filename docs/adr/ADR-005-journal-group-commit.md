# ADR-005: Local journal files with group commit; responses don't wait for fsync

Status: Accepted | Date: 2026-12-24 | Deciders: Aira Jena

## Context

Every decision must be written down: the request, the facts used, shard sequence numbers, rule-set version, decision and reasons (FR-38). This **journal** is the source of truth for three things:

- **Replay and back-testing** (FR-40 to FR-42).
- **Crash recovery:** counters are rebuilt from it (FR-44).
- **Idempotency after restart** (FR-13).

At 5,000 decisions per second, that's 5,000 writes per second, on the request path or close to it.

The key tension is **fsync**. Writing to a file normally lands in the operating system's memory first. Only `fsync` forces it onto the disk. fsync is slow compared with a memory write, and its time varies a lot between disks and machines. (The journal benchmark will measure it on the reference laptop.) If every decision waited for its own fsync, fsync would become the latency floor and the throughput ceiling.

## Options considered

| Option | Pros | Cons |
|---|---|---|
| **Local append-only segment files, group commit (fsync every 5 ms or 256 records), response doesn't wait** | Fastest durable write: sequential appends to a local file. One fsync covers many records. Request latency doesn't include disk at all. Replay is a fast sequential read. Nothing extra to run. | On a crash, up to ~5 ms of decisions may be missing. We must write our own file format, checksums and torn-write handling. |
| PostgreSQL table | Durable, queryable with SQL, already in the stack. | A network round trip and a transaction per decision, or batching logic anyway. Much slower writes. Replaying millions of rows is slower than reading a file. |
| Kafka topic | Durable, replicated, replayable, standard for event logs. | One more heavy system to run. Network trip. Overkill on one machine. Ordering is per partition, so we'd still need our own per-shard ordering ([ADR-007](ADR-007-per-shard-sequence.md)). |
| fsync per record | Nothing is ever lost after a reply. | Every record pays a full fsync. Throughput collapses and p99 includes disk latency. |
| Group commit, but wait for fsync before responding | No loss after a reply. Still batches fsyncs. | Every request waits up to 5 ms plus fsync time. That alone could break p99 ≤ 5 ms (NFR-1). |

## Decision

- The journal is a set of **local append-only segment files**, one per hour, each record with length, type, payload and a CRC32C checksum ([data and storage](../06-data-and-storage.md)).
- One **journal writer thread** takes records from a queue, writes them in batches, and calls fsync **every 5 ms or every 256 records, whichever comes first** (group commit).
- **The response to the caller does not wait for fsync.** The request handler hands the record to the writer and moves on.

### The accepted loss window, stated plainly

If the process crashes, the records that were still in the writer's queue or not yet fsynced can be lost: **at most about the last 5 ms of decisions** (NFR-5). (If only the Java process dies, data already written to the OS usually survives. If the whole machine loses power, anything not fsynced is gone. We plan for the worse case.)

**Why that's fine for risk counters:** counters are a *signal* that approximates recent behaviour. After a crash, a counter like "payments by this user in the last hour" might read 7 instead of 8 for a while. A rule with a threshold of 5 still fires. A few milliseconds of missing attempts barely changes any fraud signal, and the payment itself is recorded by the payment service, not by us.

**Why it would NOT be fine for a money ledger:** a ledger is the record of who owns what money. If a ledger told a customer "your ₹5,000 transfer is done" and then lost that record in a crash, money would be created or destroyed. A ledger must fsync (or replicate) *before* confirming. Prahari is not a ledger: it decides, it doesn't move money.

## Consequences

**Good**
- Disk latency never appears in request latency.
- Very high write throughput from batched sequential I/O.
- Simple to back up and inspect: just files.

**Bad**
- **Up to ~5 ms of decisions can vanish in a crash.** Rebuilt counters may be very slightly low.
- **A decision the caller already received may be missing from the journal.** If the caller retries that `requestId` after Prahari restarts, the idempotency cache won't know it, and the request is evaluated again. The answer could differ from the first one. We accept this: it only affects requests in the last ~5 ms before a crash.
- We own the file format: checksums, torn-write detection at the end of the last file, and reporting corruption in the middle (FR-39).
- Disk usage grows with traffic. Segments are deleted after 7 days, which also limits how far back back-tests can go.

**When the journal writer falls behind** ([design doc](../03-design-doc.md) §3 and §11): the journal queue is bounded, and a request reserves its journal slot before it scatters to the shards. If no slot is free, the request gets the fallback with `FALLBACK_OVERLOAD` **before** any counters are touched, so counters and journal stay consistent. Journal trouble never blocks a decision, and Prahari never silently drops a record. These shed requests are counted in metrics, and journal lag is exposed (NFR-10). See [07 Failure modes](../07-failure-modes.md) FM-JRN-1 and FM-JRN-3.

**What we must now do**
- Crash test: kill the process under load, restart, and check that at most the last group-commit interval is missing (NFR-5).
- Torn-write test: cut the last record in half and check the reader stops cleanly (FR-39).
- Benchmark the writer: records per second, fsync time, and batch sizes.

## How we'll know if this was wrong

- If crash tests show more than one group-commit interval of loss, the implementation or the decision is wrong.
- If the journal writer can't keep up at the target rate (queue keeps growing, or overload shedding from a full journal queue shows up in normal load tests), revisit batching or the format.
- If Prahari ever needs to guarantee "every answered decision is on disk" (for example, for audit), switch to waiting for fsync and write a new ADR.

## Interview angle

- **"You lose data on a crash? Isn't that bad?"** I lose at most ~5 ms of decisions, on purpose. Counters are risk signals, so one missing attempt barely changes them. Waiting for fsync on every request would put disk latency into every payment. For a money ledger I'd make the opposite choice.
- **"What is group commit?"** Instead of one fsync per record, collect records for up to 5 ms or 256 records and fsync once. Databases use the same trick for their write-ahead logs.
- **"Why not Kafka?"** On one machine it's an extra system and a network hop for no benefit. A local file is the fastest durable write, and replay is a sequential read. In the multi-node design, a replicated log would make more sense.
- **"How do you detect a half-written record?"** Every record has a length and a CRC32C checksum. A bad record at the very end of the last file is a torn write and is skipped. A bad record in the middle is reported as corruption.

## Related

- [Design doc](../03-design-doc.md) §9 (journal), §12 (idempotency), §13 (crash recovery)
- [Data and storage](../06-data-and-storage.md), [failure modes](../07-failure-modes.md)
- FR-13, FR-38, FR-39, FR-44, NFR-5, NFR-10 in the [requirements spec](../02-requirements-spec.md)
- [ADR-002](ADR-002-in-memory-counters.md), [ADR-007](ADR-007-per-shard-sequence.md)
- [Glossary](../glossary.md): journal, fsync, group commit, CRC, idempotency
