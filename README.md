# Prahari

**A small, rule-based, real-time payment risk engine.** Before money moves, a payment service asks Prahari "should this happen?". Prahari answers `ALLOW`, `CHALLENGE`, `REVIEW` or `BLOCK`, with reasons, within a strict time limit.

```mermaid
flowchart LR
    PAY[Payment service<br/>or the simulator] -- gRPC --> H
    PAY -- what became of<br/>the payments --> K[(Kafka)]
    K --> O

    subgraph P [Prahari, one Java process]
        H[Request<br/>virtual thread] -- "read, then add" --> S[Shards<br/>counters in memory,<br/>one owner thread each]
        S -- "counts, sums,<br/>distinct payers" --> H
        H --> R[Compiled rules<br/>and profiles<br/>swapped atomically]
        H -- record --> J[Journal writer]
        O[Outcome feed] --> S
        A[Admin API<br/>Spring Boot] --> R
        A --> B[Back-test worker]
    end

    J --> F[(Journal files)]
    F -- "recovery, replay" --> S
    F --> B
    AN[Analyst] -- REST --> A
    A <--> DB[(PostgreSQL)]
    P -- metrics --> G[Prometheus<br/>and Grafana]
```

## Key ideas

1. **Counters in memory, one owner per shard.** "Payments of this user in the last hour" is a few memory reads, not a network call. Only one thread ever touches a shard, so its events have one clear order.
2. **Exact replay.** Every decision is journaled with its number in each shard. Replaying the journal rebuilds exactly what each past decision saw, so a back-test of a new rule is honest and a crash loses at most a few milliseconds. Checked on every build: 400,000 decisions, 0 differences.
3. **A small rule language**, type-checked and compiled when a rule is published: `device.is_new && txn.amount > 10000`. It cannot run code.
4. **Safe live changes.** Rules and profiles are swapped as a whole while traffic flows. A new rule can run in shadow first, where it is only counted, and then go live for 5% of the users before it goes live for all. If it needs a counter that nobody kept until now, a job fills that counter from the journal.
5. **It hears what became of the payments.** Failures, chargebacks and confirmed frauds come through Kafka, some of them hours late. Each counts exactly once, in the window in which it happened, also if Prahari is killed in between. A confirmed fraud puts the device and the payee on a blocklist.
6. **Always an answer.** Too slow or too full? Prahari answers from a simple fallback policy within its time limit, 20 ms by default, instead of making the payment wait.

## Results

Measured on a laptop (Intel i5-11400H, 6 cores, Windows 11, Java 25) that also ran the load generator. 200,000 simulated users, ten rules. Requests are sent on a fixed schedule and timed from when they *should* have been sent, so a stall counts for everybody who had to wait. Median of five runs, or of three for snapshots, outcomes and the giant payee.

| What | Result | Target |
|---|---|---|
| Decision over gRPC at 5,000 requests/s | p50 0.19 ms, **p99 0.52 ms** | p99 ≤ 5 ms |
| Decision inside the engine at 5,000 requests/s | p50 28 µs, **p99 70 µs** | p99 ≤ 500 µs |
| Highest rate that held in every run, whole server | 5,000 requests/s (10,000 in 4 of 5 runs) | |
| Recovery from a day with 5 million decisions | **22 s** | < 60 s |
| The same with snapshots of the counters every 5 minutes | **0.95 s** | 5x faster |
| From a payment's outcome in Kafka to the first decision that knows it, at 5,000 outcomes/s | p50 5.8 ms, **p99 9.6 ms** | |
| Decisions lost when the process is killed, 40 kills, engine only | at most the last **3 ms** | ≤ 10 ms |
| Memory for the counters of 200,000 users | **710 MB** | < 2 GB |

![Latency by request rate, engine only](prahari-bench/results/2026-12-30-engine/charts/latency.svg)

**What the comparisons showed**

| Question | Answer |
|---|---|
| Counters in memory or in Redis? | In memory: the median is 2 to 3 times lower, even with Redis on the same machine. |
| Shards or locks? | **Equally fast**, which I did not expect. Shards stay, because exact replay needs one order of events. |
| Which garbage collector? | ZGC: longest pause 0.035 ms. The default one stopped everything for up to 31 ms, longer than the time limit. |
| Does a rule change slow down payments? | No, not even 100 changes per second. |
| Do snapshots slow down payments? | No: one message waits 0.1 ms, and p99 stays the same. |
| What if one payee gets 60% of all payments? | Nothing at 20,000 requests/s: its shard is 1.9% busy. With shards slowed down on purpose, 77% of the requests ended in the fallback answer, and splitting the payee over all shards brought that down to zero. |
| Is one disk flush per decision affordable? | No: the disk manages 1,800 per second. One flush every 5 ms carries every rate we tried. |

All numbers, what surprised me and how it was measured: [docs/09-benchmark-plan.md](docs/09-benchmark-plan.md). To repeat one, with `JAVA_HOME` set to a JDK 25:

```bash
prahari-bench/scripts/run.sh engine     # or grpc, redis, locks, gc, queues, shards, publish, commit, pairs, recovery, snapshots, hotkeys, outcomes, backtest
```

> Status: **Version 2 is complete.** How it was built, step by step: [docs/13-implementation-plan.md](docs/13-implementation-plan.md). Short on time? Read [three problems worth telling](docs/15-three-problems.md). Want all of it? Start with [docs/00-start-here.md](docs/00-start-here.md).

## Build and run

Requirements: JDK 25 and Docker. Gradle is not needed; the wrapper downloads it.

```bash
./gradlew build          # compile, format check, tests, coverage, framework-free check
./gradlew spotlessApply  # auto-format the code
```

See it work, with nothing else installed:

```bash
./gradlew :prahari-sim:trafficDemo    # one day of 50,000 simulated users with four kinds of fraud
./gradlew :prahari-sim:recoveryDemo   # kill the engine, restart it, compare its counters
```

Local infrastructure (Postgres, Kafka, Prometheus, Grafana, and Redis as a benchmark baseline), all bound to `127.0.0.1`:

```bash
cp .env.example .env     # then set real passwords
docker compose --env-file .env -f deploy/docker-compose.yml up -d
```

### Run the server

```bash
./gradlew -q :prahari-server:generateApiKey --args="me"   # put the name:hash line into .env, keep the key
set -a; . ./.env; set +a                                  # Git Bash, Linux or macOS
./gradlew :prahari-server:bootRun
```

In a second terminal:

```bash
export PRAHARI_API_KEY=<the key>
curl http://localhost:8080/api/v1/health
curl -H "X-Api-Key: $PRAHARI_API_KEY" -H "Content-Type: application/json" \
  http://localhost:8080/api/v1/rules/validate \
  -d '{"checkpoint": "PAYMENT", "condition": "device.is_new && txn.amount > 10000"}'
```

Send it traffic with the simulator, still in the second terminal:

```bash
./gradlew :prahari-sim:installDist
sim=prahari-sim/build/install/prahari-sim/bin/prahari-sim
$sim rules --admin http://localhost:8080                                  # publishes ten fraud rules
$sim run --seed 42 --rate 1000 --duration 60s --target localhost:9090     # prints what each kind of traffic got
```

To let Prahari hear what became of those payments, start the server with `PRAHARI_KAFKA_SERVERS=localhost:9092` in `.env`, and add `--outcomes localhost:9092` to the run. A rule such as `payee.blocklisted || chargeback_count(payee, 24h) >= 3` then has something to work with:

```bash
curl -H "X-Api-Key: $PRAHARI_API_KEY" http://localhost:8080/api/v1/blocklist
```

Ask what a new rule would have done with that traffic (Git Bash or Linux, because of `date -d`). The labels file of the run says which requests were fraud:

```bash
labels=$(ls -t data/sim/labels-*.csv | head -1)
curl -H "X-Api-Key: $PRAHARI_API_KEY" -H "Content-Type: application/json" http://localhost:8080/api/v1/backtests -d '{
  "from": "'$(date -u -d "10 minutes ago" +%FT%TZ)'", "to": "'$(date -u +%FT%TZ)'", "labelsFile": "'$(basename "$labels")'",
  "rules": [{"inline": {"id": "MULE_TRY", "checkpoint": "PAYMENT", "action": "REVIEW", "condition": "distinct_payers(payee, 1h) >= 10"}}]}'
curl -H "X-Api-Key: $PRAHARI_API_KEY" http://localhost:8080/api/v1/backtests/<job id>/report
```

Watch it in Grafana at http://localhost:3000 (user `admin`, password from `.env`): decisions, latency, fallbacks and rules in one dashboard, shards and journal in the other. A vertical line marks every new rule set. Prometheus evaluates 17 alerts at http://localhost:9091/alerts. Each has a runbook entry, and was tried out by causing the problem on purpose. All of it: [docs/11-observability.md](docs/11-observability.md).

![The overview dashboard during the game day, with 1,000 simulated requests per second on a laptop. Dashed vertical lines are new rule sets. The second one has a bad rule that blocks 28% of the payments, an alert fires, and the third one is the rollback.](docs/images/grafana-overview.png)

Kill the server during the run and start it again: it rebuilds its counters from the journal, and the answers come back.

One decision by hand, with [grpcurl](https://github.com/fullstorydev/grpcurl):

```bash
grpcurl -plaintext -import-path proto -proto prahari/v1/decision.proto \
  -d '{"request_id": "try-1", "checkpoint": "CHECKPOINT_PAYMENT", "user_id": "u1", "device_id": "d1", "payee_id": "p1", "amount_paise": 150000}' \
  localhost:9090 prahari.v1.DecisionService/Decide
```

Both APIs: [docs/05-api-spec.md](docs/05-api-spec.md).

## Honest limits

- **One machine.** If it dies, nobody answers until it is back. [How it would scale out](docs/14-multi-node-design.md) is designed, not built.
- **All traffic is simulated**, and so is the fraud. The rules catch the patterns that the simulator produces; that says nothing about real fraud.
- **Laptop numbers.** Sender and server share six cores under Windows. The numbers compare designs; they do not size a production system.
- **A flood of made-up IDs** still grows the memory; the key limit per shard is designed but not built.
- The long versions of the tests are started by hand; there is no nightly job.

## Repository layout

| Path | What lives there |
|---|---|
| `prahari-core/` | The engine: counters, shards, rules, journal, replay. Plain Java, no frameworks. |
| `prahari-server/` | The gRPC decision server and the Spring Boot admin API |
| `prahari-sim/` | Traffic simulator with labelled fraud scenarios |
| `prahari-bench/` | JMH micro-benchmarks and the load harness |
| `proto/` | gRPC contract |
| `prahari-proto/` | Java code generated from the contract |
| `deploy/` | Docker Compose, Prometheus config and alerts, Grafana dashboards |
| `docs/` | Design documents and ADRs |

## Documents

| Doc | What it covers |
|---|---|
| [00 Start here](docs/00-start-here.md) | Map of all docs and why they exist |
| [Glossary](docs/glossary.md) | Every term in plain English |
| [01 Product requirements](docs/01-product-requirements.md) | Problem, users, goals, non-goals, success metrics |
| [02 Requirements spec](docs/02-requirements-spec.md) | Numbered functional and non-functional requirements |
| [03 Design doc](docs/03-design-doc.md) | The technical design |
| [04 Rule language](docs/04-rule-language-spec.md) | The rule language |
| [05 API spec](docs/05-api-spec.md) | gRPC decision API and REST admin API |
| [06 Data and storage](docs/06-data-and-storage.md) | Postgres schema, journal format, in-memory layout |
| [07 Failure modes](docs/07-failure-modes.md) | What can break and what happens |
| [08 Test plan](docs/08-test-plan.md) | How correctness is proven |
| [09 Benchmark plan](docs/09-benchmark-plan.md) | How speed is measured honestly |
| [10 Simulator](docs/10-simulator-spec.md) | Labelled fake traffic: honest users and fraudsters |
| [11 Observability](docs/11-observability.md) | Metrics, dashboards, alerts, runbook and the game day |
| [12 Security](docs/12-security-and-privacy.md) | Threat model |
| [13 Implementation plan](docs/13-implementation-plan.md) | Milestones for V1 and V2 |
| [14 Multi-node design](docs/14-multi-node-design.md) | How it would scale out (designed, not built) |
| [15 Three problems](docs/15-three-problems.md) | The most interesting problems, told as a story |
| [ADRs](docs/adr/README.md) | Why each major decision was made |

## Tech stack

Java 25 · Gradle · gRPC · Spring Boot (admin API only) · PostgreSQL · JUnit · jqwik · Testcontainers · JMH · HdrHistogram · Micrometer/Prometheus/Grafana · Docker Compose · Kafka (outcome feed)
