# Start here: how this project is planned

> **What is this document?**
> A map of every planning document for Prahari: what each one is for, the order to read them, and what engineering teams usually call them.
> Read this first.

---

## Why engineering teams write documents before code

On well-run engineering teams, engineers rarely start a serious project by opening an editor. They write first. The reasons are practical:

1. **Writing exposes fuzzy thinking.** If you can't explain how a crash is handled in a paragraph, you won't handle it correctly in code.
2. **Changing a document is cheap. Changing code is expensive.** A reviewer who spots a design flaw in a doc saves weeks of rework.
3. **Other people can review it.** Senior engineers comment on the doc before anyone builds anything.
4. **It records *why*.** Six months later, nobody remembers why something was built a certain way. The doc does.

Different teams use different names, but the same kinds of documents appear everywhere:

| Kind of document | What it answers | Common names |
|---|---|---|
| Product requirements | *What problem are we solving, for whom, and how do we know we succeeded?* | PRD, PR/FAQ, "six-pager", one-pager |
| Requirements spec | *Exactly what must the system do, and how well?* | SRS, requirements doc, acceptance criteria |
| Design doc | *How will we build it, and what alternatives did we reject?* | Design doc, technical spec, RFC |
| Decision records | *Why did we pick option A over option B?* | ADR (Architecture Decision Record) |
| Interface specs | *What exactly goes in and out of the system?* | API spec, protocol/schema doc, language spec |
| Data design | *What is stored where, and in what format?* | Data model, schema doc |
| Failure analysis | *What can break, and what happens when it does?* | Failure modes analysis, FMEA, "what-if" doc |
| Test plan | *How do we prove it works?* | Test plan, test strategy |
| Performance plan | *How fast must it be, and how do we measure honestly?* | Benchmark plan, load-test plan |
| Operations | *How do we watch it and fix it when it breaks?* | Observability doc, runbook |
| Security review | *Who could misuse it, and how do we stop them?* | Security review, threat model |
| Project plan | *In what order do we build it, and when is each step done?* | Implementation plan, milestones, roadmap |
| Future design | *How would this grow beyond what we're building now?* | "Future work", scaling doc |

For a personal project, these documents are smaller than on a large team, but the habit is the same.

---

## The documents in this folder

Read them in this order. The first four are the foundation. Everything else builds on them.

| # | Document | In one sentence |
|---|---|---|
| 00 | [Start here](00-start-here.md) | This page. |
| — | [Glossary](glossary.md) | Every term used in these docs, explained in plain English. |
| 01 | [Product requirements](01-product-requirements.md) | The problem, who it's for, what's in and out of scope, and how we measure success. |
| 02 | [Requirements spec](02-requirements-spec.md) | Numbered list of everything the system must do (FR-…) and how well (NFR-…). |
| 03 | [Design doc](03-design-doc.md) | The main technical design: parts, threads, data flow, and the hard problems. **The most important document.** |
| 04 | [Rule language spec](04-rule-language-spec.md) | The small language fraud analysts use to write rules. |
| 05 | [API spec](05-api-spec.md) | The decision API (gRPC) and the admin API (REST). |
| 06 | [Data and storage](06-data-and-storage.md) | Postgres tables, the journal file format, and snapshots. |
| 07 | [Failure modes](07-failure-modes.md) | Everything that can go wrong, and what Prahari does about it. |
| 08 | [Test plan](08-test-plan.md) | How we prove correctness. |
| 09 | [Benchmark plan](09-benchmark-plan.md) | How we measure speed honestly. |
| 10 | [Simulator spec](10-simulator-spec.md) | The fake-traffic generator with honest users and fraudsters. |
| 11 | [Observability](11-observability.md) | Metrics, dashboards, logs and alerts. |
| 12 | [Security and privacy](12-security-and-privacy.md) | Threats and protections. |
| 13 | [Implementation plan](13-implementation-plan.md) | Milestones for Version 1 and Version 2, with "done when" checks. |
| 14 | [Multi-node design](14-multi-node-design.md) | How Prahari would run on many machines (designed, not built). |
| 15 | [Three problems worth telling](15-three-problems.md) | The most interesting problems as a story. Needs none of the other documents. |
| ADR | [Decision records](adr/) | One short file per important decision. |

---

## Version 1 and Version 2

The project is built in two versions. Every document marks which version a feature belongs to.

- **Version 1 (V1):** the complete core. A working risk engine with rules, counters, the journal, replay and back-testing, the simulator and benchmarks. Finish and measure this before starting V2.
- **Version 2 (V2):** the advanced parts. Fast crash recovery with snapshots, hot-key handling, and a Kafka feed of payment outcomes with blocklists and late events. Rules that go live for a part of the users first, new counters filled from history, and alerts that were tried out. An LLM rule assistant may follow later ([plan](13-implementation-plan.md) §2).

---

## How to use these docs while building

- **Before each milestone**, re-read the parts of the design doc it touches.
- **When you change your mind** about a design choice, write a new ADR. Don't silently edit old ones: the history of decisions is part of the value.
- **When a measured number surprises you**, write it down in the benchmark plan's results section. Surprises make the best interview stories.
- **Keep docs and code in the same repository**, so they change together.
