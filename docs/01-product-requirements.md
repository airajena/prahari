# 01 · Product requirements (PRD)

> **What is this document?**
> The "why and what" of Prahari: the problem, who uses it, what's in and out, and how we'll know it worked. No technical design here; that's in the [design doc](03-design-doc.md).
> Usually called a **PRD** (Product Requirements Document). Some teams start with a **PR/FAQ** instead: a pretend press release plus answers to hard questions. Others write a short **one-pager**.

| | |
|---|---|
| **Status** | Draft v1 |
| **Owner** | Aira Jena |
| **Last updated** | 2026-12-24 |

---

## 1. The problem

Every payment app has to answer one question before money moves: **"Should this payment happen?"**

That answer is hard to give well:

- **It must be fast.** The user is waiting. A risk check sits directly on the payment path, so it must answer within a tight time budget, typically well under 100 ms. Anything slow makes every payment slow.
- **It must be right.** Let fraud through and money is lost. Block honest users and they leave.
- **Fraud changes daily.** Fraudsters switch tactics faster than code can be released. That is the main reason to use a rules engine instead of hard-coded checks. Fraud teams need to change rules in minutes, without engineers deploying code.
- **New rules are risky.** A bad rule can block thousands of honest payments in minutes. Teams need to test rules on real traffic safely, and to ask "what would this rule have done last week?" before turning it on.

**Prahari is a small, rule-based risk engine built to handle all four of these well**, and it proves its correctness and speed with measurements.

## 2. Who uses it

| User | What they need |
|---|---|
| **Payment service** (the caller) | Send a request, get `ALLOW` / `CHALLENGE` / `REVIEW` / `BLOCK` back within a few milliseconds, every time. Never get stuck. |
| **Fraud analyst** | Write rules in a simple language. Test them safely (shadow mode, back-testing). Turn them on and off without engineers. See *why* each decision was made. |
| **On-call engineer** | See whether the system is healthy (speed, errors, overload). Recover quickly after a crash. |

In this project, the "payment service" is the **simulator**, which plays honest users and fraudsters. Later it can be the **Hisaab** payments project.

## 3. What Prahari does, in one paragraph

When a payment service is about to move money (or add a new payee), it asks Prahari. Prahari gathers facts: recent activity counters for the user, device and payee, the user's slow-changing profile, and the request itself. It runs those facts through the live rules, decides, and answers with reasons, within a strict time limit. Every decision and its facts are written to a journal. Analysts use the journal to replay the past and test new rules before they affect anyone.

## 4. Design principles

| Principle | What it means | Prahari feature |
|---|---|---|
| **Rules change without deploys** | Analysts write and change rules themselves; rules attach to fixed moments in the user journey. | Rule language, checkpoints, hot reload |
| **Shadow mode before going live** | A new rule first runs on real traffic and only logs what it would have done. | Shadow mode |
| **Counters live in memory** | Fetching data over the network adds directly to payment latency. | In-memory sliding-window and pair counters |
| **Fast facts and slow facts are separate** | Recent activity changes every second; account history changes slowly. | Live counters + nightly profiles |
| **Deterministic replay** | Every decision's facts are recorded, so the past can be replayed exactly to back-test new rules. | Journal, replay, back-testing, rollout (V2) |
| **A strict time budget** | Every request gets an answer in time, even if that answer is a fallback. | Hard time limit with fallback |
| **Friction, not only blocking** | Ask a suspicious user to prove it's them instead of turning away honest users. | `CHALLENGE` decision |

## 5. Goals

### Version 1 (the complete core)

1. Answer every decision request within a strict time limit, with a safe fallback if time runs out.
2. Let analysts write rules in a small, safe language, at two checkpoints: `PAYMENT` and `ADD_PAYEE`.
3. Keep activity counters (count, sum, distinct, pair) over 1-minute, 1-hour and 24-hour windows, in memory.
4. Use nightly profiles for slow-changing facts.
5. Support `DRAFT` → `SHADOW` → `LIVE` rule modes, with instant, atomic rule-set swaps.
6. Write every decision and its facts to a journal.
7. Replay the journal exactly, and back-test new rules against past traffic.
8. Rebuild counters after a restart by replaying the journal.
9. Never double-count a retried request (idempotency).
10. Provide a simulator with labelled honest and fraudulent traffic, and report per-rule results.
11. Provide an admin API for rules, back-tests and profiles.
12. Publish honest benchmark results.

### Version 2 (advanced)

1. Fast crash recovery using snapshots.
2. Handle hot keys (one giant payee).
3. Consume a Kafka feed of payment outcomes (success, failure, chargeback, confirmed fraud). Use it for outcome counters and blocklists.
4. Handle late and out-of-order events correctly.
5. Gradual rollout: a rule can be live for a percentage of users, or for one segment only.
6. Fill a new counter from journal history (backfill), so that a new rule does not have to wait a day.
7. Alerts, each one rehearsed together with its runbook entry.

**Maybe later:** an LLM assistant that turns plain-English rule ideas into rule-language drafts, always checked by the compiler and back-testing ([plan](13-implementation-plan.md) §2).

## 6. Non-goals (things we deliberately won't do)

Saying "no" clearly is as important as saying "yes".

- **No machine learning.** Prahari is rule-based. Real systems combine rules with ML, but rules plus counters are enough to show the engineering, and every decision can be explained.
- **No rule-editing web UI.** The REST API is enough.
- **No multi-machine deployment.** Prahari runs on one machine. How it *would* scale is written up in the [multi-node design](14-multi-node-design.md), but not built.
- **No real money, real users or real personal data.** All data is simulated.
- **No stream-processing framework** (Flink, Kafka Streams). Building the counter engine is the point of the project.
- **Not production-grade.** It's a small version of a real system, and the docs and resume will say so.

## 7. How we'll know it worked (success metrics)

| Area | Metric | Target |
|---|---|---|
| **Correctness** | Replaying recorded facts reproduces live decisions | 100% match |
| **Correctness** | Recomputing counters from the journal reproduces live counter values | 100% match |
| **Correctness** | Decisions that saw a mix of old and new rules during a swap | 0 |
| **Correctness** | Retried requests that changed counters twice | 0 |
| **Speed** | End-to-end decision latency at 5,000 requests/second on a laptop | p99 ≤ 5 ms (first target; adjust after measuring and record why) |
| **Speed** | Requests answered after the time limit | 0 |
| **Speed** | In-memory counters vs a Redis baseline | Clearly faster, measured and charted |
| **Detection (simulated)** | Per rule: share of fraud caught and share of honest users affected | Reported for every rule |
| **Recovery** | Restart rebuilds correct counters | 100% match with pre-crash state, minus at most the last few milliseconds (see design doc) |
| **Recovery (V2)** | Recovery time with snapshots vs full replay | Measured and charted |

## 8. Fraud scenarios the system must catch (simulated)

1. **Account takeover:** a burst of payments from a brand-new device, often to new payees, with amounts far above normal.
2. **Money mule:** one new payee receives payments from many different payers within an hour.
3. **Card testing:** many tiny payments in a short time from one user or device.
4. **Payee-add spree:** many new payees added in a short time before large payments.

## 9. Risks

| Risk | What we'll do |
|---|---|
| Scope creep: never finishing | V1 has a fixed list. V2 starts only after V1 is measured. |
| Numbers that look inflated | Every number comes with hardware, settings and a script to reproduce it. |
| Not understanding generated code | Write the core (counters, shards, journal) by hand, and explain every design choice in an ADR. |
| Concurrency bugs that tests miss | Property-based tests, a reference implementation to compare against, and deterministic replay checks. |

## 10. Open questions

- Exact latency targets: set after the first benchmark, and record any change in the benchmark plan.
- Which LLM provider to use for the V2 rule assistant: decide at V2 start.
