# ADR-001: Java 25 LTS and Gradle (Kotlin DSL), multi-module

Status: Accepted | Date: 2026-12-24 | Deciders: Aira Jena

## Context

We need a language and a build tool before writing any code.

Prahari's needs:

- **Low, steady latency.** The garbage collector (GC) must not cause long pauses (NFR-1, NFR-2).
- **Lots of waiting threads.** Each request mostly waits for shards. Cheap threads help ([ADR-012](ADR-012-virtual-threads-for-requests.md)).
- **Strong library support** for gRPC, Spring Boot, primitive collections, JMH benchmarks and property tests.
- **Clean separation.** `prahari-core` must not depend on any web framework (NFR-13). The build should enforce that, not just a promise.
- **Long-term support (LTS).** A version that gets updates for years, so the project doesn't rot.

Java has two current LTS releases that matter here: **Java 21** and **Java 25**. For the build, the two common choices in Java are **Maven** and **Gradle**.

## Options considered

| Option | Pros | Cons |
|---|---|---|
| **Java 25 (LTS)** | Latest LTS. Virtual threads no longer get stuck ("pinned") inside `synchronized` blocks (JEP 491, fixed in JDK 24). Generational ZGC is the standard ZGC mode. Records, sealed types and pattern matching are all final. | Newer, so a library or tool might lag behind. Fewer blog posts and Stack Overflow answers than 21. |
| Java 21 (LTS) | Very widely used. Virtual threads, records, pattern matching all available. Every library supports it. | Virtual threads can pin their carrier thread inside `synchronized` code, which hurts when libraries use `synchronized`. Generational ZGC exists but must be switched on with a flag. |
| **Gradle, Kotlin DSL, multi-module** | Each module (`prahari-core`, `prahari-server`, `prahari-sim`, `prahari-bench`) has its own dependency list, so core *can't* accidentally import Spring. Incremental builds and build cache. Easy custom tasks (proto generation, benchmark runs). Kotlin DSL gives auto-complete and type checks in the IDE. | Steeper learning curve than Maven. Build scripts are code, so they can get clever and confusing. The Gradle daemon makes the first build slow. |
| Maven | Simple, very predictable, huge ecosystem. Multi-module works too. | XML is verbose. Custom tasks (like "run the load harness") are clumsier. Slower incremental builds. |

**Honest note:** Java 21 would also work. Nothing in Prahari *requires* Java 25. Maven would also work. These are "best fit" choices, not "only possible" choices.

## Decision

Use **Java 25 (LTS)** and **Gradle with the Kotlin DSL**, as a multi-module build:

```
prahari-core    plain Java, no Spring (NFR-13)
prahari-server  Spring Boot admin API + gRPC server + wiring
prahari-sim     simulator
prahari-bench   JMH benchmarks + load harness
```

Why Java 25 over 21, in one line: the request path runs on virtual threads, and JEP 491 removes the biggest practical trap with them (pinning inside `synchronized`, which libraries we don't control may use). Generational ZGC being the default mode is a bonus for keeping GC pauses short.

## Consequences

**Good**
- Virtual threads are safer to use with third-party libraries.
- Module boundaries enforce "core has no framework" at compile time.
- One build tool runs tests, benchmarks, proto generation and the simulator.

**Bad**
- A library could lack Java 25 support or have bugs on it.
- Gradle adds learning time for a first-time user.

**What we must now do**
- In the first milestone of the [implementation plan](../13-implementation-plan.md), check that every key library (grpc-java, Spring Boot, Agrona or fastutil, JCTools, Caffeine, jqwik, JMH, Testcontainers) builds and runs on Java 25. Record the versions.
- Record the JDK version and GC flags with every benchmark result (NFR-12).
- Pin the Java version with a Gradle toolchain, so every machine builds with the same JDK (NFR-14).

## How we'll know if this was wrong

- If a must-have library doesn't work on Java 25 and has no workaround within a day, switch to Java 21 and write a new ADR that supersedes this one.
- If the Gradle build becomes something we can't explain line by line, simplify it (or consider Maven) in a new ADR.

## Interview angle

- **"Why Java 25 and not 21?"** Both are LTS. I use virtual threads on the request path. Java 24 fixed virtual threads pinning inside `synchronized` (JEP 491), and 25 is the first LTS with that fix. Java 21 would have worked, with more care.
- **"Why Java at all for a low-latency system?"** Java with a modern GC, an allocation-free hot path and good tooling (JMH, JFR) can give predictable low latency. The real reason is that I know Java well and its tooling lets me *prove* the latency, not assume it: the benchmark plan measures p99 and checks allocation with JFR.
- **"Why Gradle?"** Mainly module isolation: `prahari-core` physically can't depend on Spring. Maven can do multi-module too; I preferred Gradle's custom tasks for benchmarks and proto generation.

## Related

- [Design doc](../03-design-doc.md) §5 (threading), §15 (tech stack and repo layout)
- NFR-12, NFR-13, NFR-14 in the [requirements spec](../02-requirements-spec.md)
- [ADR-012](ADR-012-virtual-threads-for-requests.md) (virtual threads)
- [Glossary](../glossary.md): GC, thread
