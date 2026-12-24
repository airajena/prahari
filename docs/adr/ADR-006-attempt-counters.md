# ADR-006: Counters count attempts, and read-and-add is one atomic step

Status: Accepted | Date: 2026-12-24 | Deciders: Aira Jena

## Context

Two questions about counters sound small but change what the system catches:

1. **What gets counted?** Every request at a checkpoint (an *attempt*), or only payments that went through?
2. **When is it counted?** Is "read the current value" and "add this request" one step or two?

The forces:

- **Card testing** (a fraud scenario we must catch): a fraudster fires many tiny payments to see which stolen cards work. Most get blocked or fail. If we only counted successes, the burst would be nearly invisible.
- **Prahari decides before the payment happens.** At decision time, nobody knows yet if the payment will succeed. Success is only known later (the V2 outcome feed, FR-52).
- **Bursts arrive concurrently.** Ten requests from the same fraudster can arrive within a millisecond. If each one reads "count = 4" before any of them adds itself, a rule like `count(user, 1m) > 5` never fires.
- **FR-17:** values seen by a decision describe history *before* that request; then the request is added.

## Options considered

| Option | Pros | Cons |
|---|---|---|
| **Count attempts** (every request at a checkpoint, including blocked ones) | Catches card testing and bursts. Known at decision time, no waiting for outcomes. Simple and deterministic. | Honest users who retry (with new `requestId`s) also raise their counts. "Count" means attempts, not payments, so rule writers must know that. |
| Count only successful payments | Matches the business meaning of "spent today". | Not known at decision time. Hides card testing and blocked bursts. Needs the outcome feed, which is V2. |
| **Read and add as one atomic step in the shard** | No request can slip between another's read and add. Bursts are counted correctly. Matches FR-17 exactly. Each event gets one shard sequence number, which makes replay exact ([ADR-007](ADR-007-per-shard-sequence.md)). | The add happens even if the decision ends up `BLOCK` or fallback. That's intended, but it means we can't "undo" a count. |
| Read first, add later (separate steps) | Could add only after the decision, so blocked requests aren't counted. | Classic check-then-act race: concurrent requests all read the same old value. A burst of 10 can look like 1. Two messages per shard per request. Replay gets harder: the read and the add would have different positions in the shard's order. |

## Decision

- **Counters count attempts.** Every request at a checkpoint is added, whatever the decision, including `BLOCK` and fallback decisions (FR-18).
- **Read-and-add is one message, handled in one go by the shard's owner thread.** The shard returns the values *before* this event, then adds the event (FR-17). Because only the owner thread touches its keys ([ADR-003](ADR-003-single-owner-shards.md)), nothing can come between the read and the add.
- "Successful amount" style counters come later as separate **outcome counters**, fed by the V2 outcome feed (FR-53). They don't replace attempt counters.

## Consequences

**Good**
- Card testing, account-takeover bursts and payee-add sprees show up in counters immediately.
- No race conditions in counting, without any locks.
- Each event has exactly one position in its shard's order, so recompute can reproduce it.

**Bad**
- **Honest retries inflate counts.** A user whose payment fails and who taps "pay" three times has three attempts. Thresholds must allow for this. (Same-`requestId` retries are *not* double-counted, thanks to idempotency, FR-11.)
- **Counting can't be undone.** A blocked attempt stays counted. That's the point, but it can push an honest user over a threshold faster after one false positive.
- **Late shard replies still count.** If the deadline passes and the fallback is returned, the shard may still apply the event. That's correct (the attempt happened), and it's recorded (design doc §11).

**Partial overload** ([design doc](../03-design-doc.md) §11): a full shard queue triggers an immediate fallback (FR-9). If some of a request's shards already accepted their messages before another shard's queue turned out to be full, the messages already accepted are still applied (the attempt is partly counted on those shards), and their shard sequence numbers are recorded in the journal, exactly like late replies. This keeps recompute exact. A request rejected before *any* message is queued is not counted at all; it appears only in the overload metric. See [07 Failure modes](../07-failure-modes.md) FM-REQ-3.

**What we must now do**
- Unit test: blocked and fallback requests are counted (FR-18).
- Concurrency test: fire N simultaneous requests for one user and check that the i-th one sees exactly i−1 earlier attempts in some order, and the final count is N.
- Rule-writing guidance in the [rule language spec](../04-rule-language-spec.md): `count` means attempts.

## How we'll know if this was wrong

- If the simulator shows that honest users hit attempt-based thresholds often (for example, more than about 1% of honest users affected by a rule that's meant to catch bursts), we may need a separate "accepted payments" counter alongside attempts. That would be an addition, not a reversal.

## Interview angle

- **"Why count blocked payments?"** Because fraud shows up in attempts. Card testing is mostly failures. If you only count successes, a fraudster blocked 50 times looks like a quiet user.
- **"How do you avoid a race when two requests hit the same counter?"** The read and the add are one message to the single thread that owns that counter. No other request can run in between. No locks needed.
- **"Doesn't that punish honest users who retry?"** Somewhat. Same-request retries are de-duplicated by `requestId`. New attempts do count, so thresholds are tuned with the simulator, which reports how many honest users each rule affects.

## Related

- [Design doc](../03-design-doc.md) §7 ("Read then add" is one atomic step), §11 (late replies, load shedding), §12 (idempotency)
- FR-9, FR-11, FR-17, FR-18, FR-52, FR-53 in the [requirements spec](../02-requirements-spec.md)
- [ADR-003](ADR-003-single-owner-shards.md), [ADR-007](ADR-007-per-shard-sequence.md)
- [Glossary](../glossary.md): counter, atomic, card testing, idempotency
