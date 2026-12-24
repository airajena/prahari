# ADR-009: Rules only: no machine learning, no Flink or Kafka Streams

Status: Accepted | Date: 2026-12-24 | Deciders: Aira Jena

## Context

Real fraud systems usually have two kinds of "intelligence":

- **Rules** written by people ("if more than 20 different payers in an hour, REVIEW").
- **Machine learning (ML) models** that score each payment from many signals.

And they often compute counters with a **stream-processing framework** such as Apache Flink or Kafka Streams.

Prahari is a portfolio project with a clear goal: show backend and systems engineering (concurrency, latency, durability, exact replay) that can be explained in an interview. The forces:

- **Time and focus.** ML needs labelled data, training pipelines, feature stores and model evaluation. That's a different field, and learning it would take the project away from its purpose.
- **Explainability.** Every decision should be explainable by its reason codes (FR-2). Rule matches are easy to explain; model scores are not.
- **The engineering is the point.** If Flink computes the windowed counters, the hardest and most interesting part of Prahari is done by someone else's code ([PRD](../01-product-requirements.md) non-goals).
- **Rules are still a real, current need.** Fraudsters change tactics faster than models can be retrained and code can be released, so fraud teams rely on rules they can change in minutes.

## Options considered

| Option | Pros | Cons |
|---|---|---|
| **Rules only, with our own counter engine** | Every decision is explainable. Rules change in minutes (hot reload). All the hard engineering is ours to build and explain. No new domain to learn. | Rules miss patterns nobody thought to write down. Thresholds need manual tuning. Not how production fraud systems work end to end. |
| Add ML models (alone or with rules) | Catches subtle patterns. Industry standard for scoring. | Needs labelled data, training, monitoring for drift and a model-serving path. A different skill set. Harder to explain decisions. Our simulated data would make any model look better than it is. |
| Flink for counters | Mature. Handles state, windows, late events and checkpointing. Scales across machines. | Hides the counter engine we want to build. Heavy to run on a laptop. Counters are usually updated *after* the event flows through the pipeline, so a decision may not see the last few events. Exact per-decision replay is harder to show. |
| Kafka Streams for counters | Lighter than Flink, a library rather than a cluster. Good windowing support. | Same "hides the engineering" problem. Needs Kafka on the request path. Same timing gap between event and counter update. |

## Decision

- **Rules only.** No ML models in V1 or V2.
- **Our own in-memory counter engine** ([ADR-002](ADR-002-in-memory-counters.md), [ADR-003](ADR-003-single-owner-shards.md), [ADR-010](ADR-010-twelve-bucket-windows.md)). No Flink, no Kafka Streams.
- Kafka appears only in V2, as an **input feed** of payment outcomes (FR-52), not as the counter engine.
- The only AI in the project is the V2 **LLM rule assistant**, which drafts rules that the compiler checks and back-testing measures. It never decides payments (FR-58 to FR-60).

**Honest note:** production fraud systems usually combine rules and ML. Prahari deliberately builds only the rules half, and the docs and resume say so.

## Consequences

**Good**
- Every decision is explained by rule IDs.
- The counter engine, sharding, journal and replay are all ours. That's the interview material.
- Fast iteration: change a rule, back-test it, shadow it, publish it.
- One process, a few dependencies, runs on a laptop.

**Bad**
- **Detection is limited** to the patterns rules describe. Results on simulated traffic will look cleaner than real life, because the simulator's fraudsters follow known patterns. The simulator report must say this.
- **We give up Flink's battle-tested features** (state backends, exactly-once checkpointing, scaling out). We rebuild a small version of some of them (windows, late events in V2, recovery) and must test them hard.
- Someone may ask "why not ML?" in every interview. That's fine: this ADR is the answer.

**What we must now do**
- Make sure the [rule language](../04-rule-language-spec.md) and counters are expressive enough to catch the four simulated fraud scenarios.
- Report per-rule detection and false positives from the simulator, honestly labelled as simulated.
- Describe in the [multi-node design](../14-multi-node-design.md) where an ML score could plug in later (for example, as one more fact rules can read).

## How we'll know if this was wrong

- If rules can't catch one of the four simulated fraud scenarios without also hurting many honest users (for example, more than about 5% of honest users affected), the language or counters are too weak. Extend them first. Only consider ML if that fails.
- If we find ourselves rebuilding most of a stream processor (exactly-once, distributed state), stop and reconsider.

## Interview angle

- **"Why no ML? Isn't that how real fraud systems work?"** Real systems combine both. Rules stay because fraudsters act faster than models can be retrained. I built the rules half because it's where the backend engineering is: low-latency counters, safe hot reload, exact replay. ML could plug in later as one more fact.
- **"Why not Flink?"** Flink would compute the windowed counters for me, and that's the part I wanted to build and understand. Also, an in-process counter engine lets a decision see its own previous events immediately, which a separate stream pipeline usually can't guarantee.
- **"What does your system miss compared to a real one?"** Unknown patterns that no rule describes, multi-machine scale, and real-world data. I say that up front.

## Related

- [PRD](../01-product-requirements.md) §1 (the problem), §6 (non-goals)
- [Design doc](../03-design-doc.md) §7 (counters), §14.3 (outcome feed), §14.5 (LLM rule assistant)
- FR-2, FR-52, FR-58 to FR-60 in the [requirements spec](../02-requirements-spec.md)
- [ADR-002](ADR-002-in-memory-counters.md), [ADR-004](ADR-004-own-rule-language.md), [ADR-010](ADR-010-twelve-bucket-windows.md)
- [Glossary](../glossary.md): rule, counter, false positive, hot reload
