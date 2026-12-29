# Prahari

**A small, rule-based, real-time payment risk engine.** Before money moves, a payment service asks Prahari "should this happen?". Prahari answers `ALLOW`, `CHALLENGE`, `REVIEW` or `BLOCK`, with reasons, within a strict time limit.

It focuses on three hard problems in payment risk checking:

1. **Speed:** in-memory sharded counters with one owner thread per shard and no locks.
2. **Exact replay:** per-shard sequence numbers let the journal reproduce exactly what every past decision saw, so back-tests are honest.
3. **Safe live changes:** rule sets and profiles swap atomically while traffic flows, with shadow mode for testing rules.

> Status: **in development** (Version 1). Progress follows the milestones in [docs/13-implementation-plan.md](docs/13-implementation-plan.md). New here? Start with [docs/00-start-here.md](docs/00-start-here.md).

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

Local infrastructure (Postgres, Prometheus, Grafana, and Redis as a benchmark baseline), all bound to `127.0.0.1`:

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

Ask what a new rule would have done with that traffic (Git Bash or Linux, because of `date -d`). The labels file of the run says which requests were fraud:

```bash
labels=$(ls -t data/sim/labels-*.csv | head -1)
curl -H "X-Api-Key: $PRAHARI_API_KEY" -H "Content-Type: application/json" http://localhost:8080/api/v1/backtests -d '{
  "from": "'$(date -u -d "10 minutes ago" +%FT%TZ)'", "to": "'$(date -u +%FT%TZ)'", "labelsFile": "'$(basename "$labels")'",
  "rules": [{"inline": {"id": "MULE_TRY", "checkpoint": "PAYMENT", "action": "REVIEW", "condition": "distinct_payers(payee, 1h) >= 10"}}]}'
curl -H "X-Api-Key: $PRAHARI_API_KEY" http://localhost:8080/api/v1/backtests/<job id>/report
```

Watch it in Grafana at http://localhost:3000 (user `admin`, password from `.env`): decisions, latency, fallbacks and rules in one dashboard, shards and journal in the other. A vertical line marks every new rule set. All metrics and the log format: [docs/11-observability.md](docs/11-observability.md).

![The overview dashboard with 1,000 simulated requests per second on a laptop. The dashed vertical line is a new rule set.](docs/images/grafana-overview.png)

Kill the server during the run and start it again: it rebuilds its counters from the journal, and the answers come back.

One decision by hand, with [grpcurl](https://github.com/fullstorydev/grpcurl):

```bash
grpcurl -plaintext -import-path proto -proto prahari/v1/decision.proto \
  -d '{"request_id": "try-1", "checkpoint": "CHECKPOINT_PAYMENT", "user_id": "u1", "device_id": "d1", "payee_id": "p1", "amount_paise": 150000}' \
  localhost:9090 prahari.v1.DecisionService/Decide
```

Both APIs: [docs/05-api-spec.md](docs/05-api-spec.md).

## Repository layout

| Path | What lives there |
|---|---|
| `prahari-core/` | The engine: counters, shards, rules, journal, replay. Plain Java, no frameworks. |
| `prahari-server/` | The gRPC decision server and the Spring Boot admin API |
| `prahari-sim/` | Traffic simulator with labelled fraud scenarios |
| `prahari-bench/` | JMH micro-benchmarks and the load harness |
| `proto/` | gRPC contract |
| `prahari-proto/` | Java code generated from the contract |
| `deploy/` | Docker Compose, Prometheus config and Grafana dashboards |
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
| [11 Observability](docs/11-observability.md) | Metrics, dashboards, runbook |
| [12 Security](docs/12-security-and-privacy.md) | Threat model |
| [13 Implementation plan](docs/13-implementation-plan.md) | Milestones for V1 and V2 |
| [14 Multi-node design](docs/14-multi-node-design.md) | How it would scale out (designed, not built) |
| [ADRs](docs/adr/README.md) | Why each major decision was made |

## Tech stack

Java 25 · Gradle · gRPC · Spring Boot (admin API only) · PostgreSQL · JUnit · jqwik · Testcontainers · JMH · HdrHistogram · Micrometer/Prometheus/Grafana · Docker Compose · *(V2)* Kafka
