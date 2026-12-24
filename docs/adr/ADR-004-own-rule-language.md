# ADR-004: Our own small rule language, compiled to a lambda tree

Status: Accepted | Date: 2026-12-24 | Deciders: Aira Jena

## Context

Fraud analysts must write and change rules without engineers deploying code, because fraud tactics change faster than code can be released.

A rule looks like: "if the amount is over ₹10,000 and the device is new, then CHALLENGE". We need a way to write these as text and run them on every request.

The forces:

- **Safe:** a rule must never run arbitrary code, read files or call the network (FR-30, NFR-11). Rules come from people, not from code review.
- **Fast:** rules run on every request inside a 500 µs engine budget (NFR-2). No parsing text per request.
- **Checkable:** bad rules must be rejected at publish time with a clear message, line and column (FR-27), including type errors like comparing an amount to `true` (FR-28).
- **Self-describing:** the compiler must list which counters and profile fields each rule needs, so Prahari keeps exactly those counters (FR-19, FR-29).
- **Deterministic:** the same facts must always give the same result, for honest replay (FR-40).

## Options considered

| Option | Pros | Cons |
|---|---|---|
| **Our own small language**, hand-written parser, compiled to a tree of Java lambdas | Only the features we allow exist, so it's safe by design. We control error messages. Easy to walk the syntax tree and list needed counters. Compiled once at publish time. Lambda trees run fast once the JIT warms up. | We must design, write, test and document a parser and type checker. Analysts learn a new (small) language. No ready-made editor support. |
| SpEL (Spring Expression Language) | Ready-made, well documented, already in the Spring world. | Designed to reach into Java objects and call methods. Locking it down safely takes care, and one mistake is a code-execution hole. Hard to extract "which counters does this use?". Ties core rule logic to Spring (NFR-13). |
| MVEL | Ready-made expression language with a compiled mode. | A general scripting language that can call Java code. Same safety and "which counters?" problems as SpEL. |
| Drools | A full, mature business rules engine. | Heavy: its own rule format, engine and concepts to learn. Built for complex rule chaining we don't need. Hard to control latency and allocation. Overkill for "if this, then that action". |
| Embedded JavaScript (a JS engine inside the JVM) | Analysts may already know JS. Very flexible. | Far too powerful for rules: loops, functions, possible infinite loops. Sandboxing is hard. Large runtime, and latency is harder to predict. |
| Generating bytecode per rule | Potentially the fastest option. | Much harder to write and debug. Bad bytecode can crash or confuse the JVM. The speed gain over a lambda tree is unproven for small rules. |

## Decision

Build **our own small rule language** ([rule language spec](../04-rule-language-spec.md)):

1. A **hand-written parser** turns rule text into a syntax tree, with line and column in every error.
2. A **type checker** rejects wrong types.
3. A **dependency pass** walks the tree and lists every counter and profile field used.
4. A **compiler** turns the tree into a **tree of small Java lambda objects**. Evaluating a rule is just calling the top lambda with the request's facts.

It is *not* interpreted from text on each request, and *not* turned into raw bytecode.

The language has no loops, no assignment, no function definitions and no access to Java classes. It can only read facts and compare them.

## Consequences

**Good**
- Safe by construction: there is no syntax for anything dangerous.
- Clear compile errors for analysts.
- Exact list of needed counters per rule set, which drives counter maintenance (FR-19) and the feature planner.
- Pure functions of facts, so facts replay is deterministic.
- `prahari-core` stays free of Spring (NFR-13).

**Bad**
- **More code to own.** Parser, type checker and compiler need thorough tests (valid and invalid inputs, error positions).
- **Limited expressiveness on purpose.** Some rule ideas need a new built-in function, which means a code change and a language spec update.
- **Lambda trees aren't the theoretical fastest.** Each node is a virtual call. We accept that unless benchmarks say otherwise.
- Analysts must learn our syntax. The spec and examples must be good. (The V2 LLM assistant helps here, always checked by the compiler, FR-58 to FR-60.)

**What we must now do**
- Compiler test suite: every error type, with line and column.
- A security test showing no rule text can call Java code or touch the outside world (FR-30).
- A JMH benchmark of rule evaluation per request, so "fast enough" is a number.

## How we'll know if this was wrong

- If rule evaluation takes more than about 20% of engine-only latency in profiling, consider bytecode generation (new ADR).
- If analysts keep needing features we don't have (more than a handful of language changes per milestone), reconsider an existing, locked-down expression language.

## Interview angle

- **"Why write your own parser? Isn't that reinventing the wheel?"** Existing expression languages are built to reach into Java objects, and that's exactly what rules must *not* do. A small language is safe by design, gives better errors, and lets the compiler list which counters each rule needs. That last part is what lets Prahari keep only needed counters.
- **"Why a lambda tree instead of bytecode?"** It's simple, debuggable, and the JIT optimizes it well. Bytecode generation is harder and the gain is unproven at this size. I benchmark evaluation so I can revisit with numbers.
- **"How do you stop a bad rule from taking down the system?"** It can't loop or call code, so it can't hang. Publishing compiles everything first: if one rule fails, nothing changes (FR-33). New rules start in shadow mode and can be back-tested first.

## Related

- [Design doc](../03-design-doc.md) §10 (rules: lifecycle and hot swap)
- [Rule language spec](../04-rule-language-spec.md)
- FR-26 to FR-30, FR-33, FR-40, NFR-11, NFR-13 in the [requirements spec](../02-requirements-spec.md)
- [ADR-009](ADR-009-rules-only-no-flink.md) (rules only)
- [Glossary](../glossary.md): rule, rule set, DSL, compile, shadow mode
