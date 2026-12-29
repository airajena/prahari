# ADR-008: gRPC for decisions; Spring Boot only for admin

Status: Accepted | Date: 2026-12-24 | Deciders: Aira Jena

## Context

Prahari has two very different kinds of callers:

| | Decision traffic | Admin traffic |
|---|---|---|
| Who | Payment services (the simulator) | Fraud analysts, on-call engineers |
| How much | Thousands of requests per second | A few requests per minute |
| How fast | p99 ≤ 5 ms end to end (NFR-1) | Seconds are fine |
| What matters | Latency, low allocation, deadlines | Ease of use, familiar REST, validation, auth |

One framework that's great for one of these is usually wrong for the other. We also want `prahari-core` to have no web framework at all (NFR-13).

## Options considered

| Option | Pros | Cons |
|---|---|---|
| **gRPC (grpc-java + Protocol Buffers) for decisions** | Compact binary messages, cheaper to parse than JSON. A typed schema in a `.proto` file, with generated client code for the simulator. Built-in deadlines, which fit our time limit. HTTP/2 lets many requests share one connection. Standard for service-to-service calls. | Not human-readable. Can't test with a browser or plain `curl`; needs a gRPC client tool. Protobuf code generation adds a build step. |
| REST + JSON for decisions | Universal and easy to debug. Every tool understands it. | JSON parsing creates many objects (garbage) and is slower. No enforced schema. No built-in deadline. Bigger messages. |
| **Spring Boot (REST) for admin** | Industry standard. Validation, error handling, security filters and Actuator metrics out of the box. Fast to build CRUD endpoints. | Heavier per request (filters, proxies, reflection). Fine at a few requests per minute. |
| Spring on the decision hot path (Spring MVC or Spring-managed handlers for every decision) | One framework for everything. Familiar. | Extra layers on every request add latency and allocation. Pulls Spring towards core code, against NFR-13. Harder to reason about what runs per request. |

## Decision

- **Decisions use gRPC** (grpc-java, port `9090`), defined in `proto/`. Request handlers run on virtual threads ([ADR-012](ADR-012-virtual-threads-for-requests.md)) and call straight into `prahari-core`.
- **Admin uses Spring Boot REST** (port `8080`): rules, publish, rollback, back-tests, profile reload, health and metrics (FR-46, FR-47).
- Both live in one process, `prahari-server`. Spring may create and start the gRPC server at startup (wiring), but **no Spring code runs per decision**: no Spring MVC, filters or proxies on that path.

## Consequences

**Good**
- The decision path is lean and measurable: grpc-java, then our own code.
- The `.proto` file is a clear, versioned contract for callers ([API spec](../05-api-spec.md)).
- gRPC deadlines from the caller line up with Prahari's own time limit.
- Analysts still get a normal REST API that's easy to script.
- `prahari-core` stays framework-free and easy to unit test.

**Bad**
- **Two API styles to learn, document and secure.**
- **Harder to debug decisions by hand** than with REST.
- **Two servers share one process and one CPU.** A heavy admin action (like starting a back-test) runs in the same JVM. Back-tests use a separate low-priority thread (FR-43), but we must watch for interference.
- Protobuf objects are allocated per request. The *shard* path stays allocation-free (NFR-7), but the request path as a whole isn't. We accept that.

**What we must now do**
- Measure end-to-end gRPC latency separately from engine-only latency, so we know how much the transport costs (NFR-1 vs NFR-2).
- Optional but useful: a small REST decision endpoint in the benchmark module only, to chart gRPC vs REST+JSON with numbers. (Not part of the product API.)
- Admin API protected by an API key (FR-47).

## How we'll know if this was wrong

- If gRPC transport and protobuf handling take most of the 5 ms p99 budget in profiling, look at the gRPC setup (executor, message size) before anything else.
- If the REST+JSON benchmark comes within about 10% of gRPC end to end, the "speed" reason is weak, and the main remaining reasons are the schema and deadlines. Record that honestly.

## Interview angle

- **"Why gRPC instead of REST?"** Service-to-service, high volume, tight latency. Binary protobuf is cheaper to parse than JSON, the schema is enforced, and gRPC has deadlines built in, which match my time limit. Analysts get REST because that's what's easy for humans.
- **"Why not Spring for everything?"** Spring is great for the admin side. On the decision path, I wanted to know exactly what runs per request and keep allocation low. So Spring wires the app together but isn't in the per-decision code.
- **"How would a caller handle Prahari being slow?"** It sets a gRPC deadline. Prahari also enforces its own time limit and returns a fallback, so at most 1 in 10,000 answers comes later than the limit plus 1 ms (NFR-3).

## Related

- [Design doc](../03-design-doc.md) §2 (big picture), §4 (components), §5 (threading), §15 (tech stack)
- [API spec](../05-api-spec.md)
- FR-46, FR-47, NFR-1, NFR-2, NFR-3, NFR-13 in the [requirements spec](../02-requirements-spec.md)
- [ADR-001](ADR-001-java-and-gradle.md), [ADR-012](ADR-012-virtual-threads-for-requests.md)
- [Glossary](../glossary.md): gRPC, REST, latency
