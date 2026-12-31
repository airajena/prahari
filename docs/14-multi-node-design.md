# 14 · Multi-node design

> **What is this document?**
> How Prahari would grow from one machine to many: splitting counters across machines, routing requests, keeping copies for failover, adding machines without downtime, and keeping rule versions in step.
> Often called a **scaling design**, a **"future work" design doc**, or a **"v-next" RFC**. It is common to write one before it's needed, so today's code doesn't accidentally block tomorrow's growth.

| | |
|---|---|
| **Status** | Reviewed against the finished Version 2 (§15) |
| **Owner** | Aira Jena |
| **Last updated** | 2026-12-30 |
| **Builds on** | [03 Design doc](03-design-doc.md), [06 Data and storage](06-data-and-storage.md), [07 Failure modes](07-failure-modes.md) |

> **STATUS: DESIGNED, NOT BUILT.**
> Nothing in this document is implemented. Prahari V1 and V2 run on **one machine** ([01 PRD](01-product-requirements.md) §6, non-goals). This document exists to show the single-machine design can grow, to keep V1 code from closing doors, and to prepare for system-design interview questions. Numbers here are rough estimates, not measurements. [§15](#15-what-building-version-2-taught-this-design) says which of them have been checked since, and what this design had missed.

---

## 1. Why would Prahari need more than one machine?

Three reasons, in the order a real team would hit them:

| Reason | The problem on one machine | What fixes it |
|---|---|---|
| **Availability** | One machine is a single point of failure ([03 Design doc](03-design-doc.md) §17). If it dies, every payment falls back until it's replaced. | **Replication**: a standby copy on another machine (§7). |
| **Memory** | Counters for 200,000 users take about 660 MB ([06](06-data-and-storage.md) §4.5), roughly 3.3 KB per user once devices, payees and pairs are included. 100 million users would need about 330 GB. No single affordable machine holds that comfortably. | **Partitioning**: split the keys across machines (§3). |
| **Throughput** | One machine's CPU cores cap requests per second. | Partitioning again: more machines, more cores. |

**Rough sizing example (100 million users):** about 330 GB of counters. If each machine gives 40 GB of heap to counters, that's about 9 primary machines, plus 9 replicas = **about 18 machines**. A rough number, but it shows the shape: this is a "tens of machines" system, not thousands.

---

## 2. Goals and non-goals of this design

**Goals**

1. Keep the single-machine guarantees: each decision uses exactly one rule set (FR-5), counters read "before this event" (FR-17), and replay is exact (FR-41).
2. Keep the time limit: a decision still answers within 20 ms, nearly always in a few ms.
3. Survive the loss of any one machine with only seconds of fallbacks.
4. Add or remove machines without stopping traffic.

**Non-goals**

- Zero data loss on failover. Like the journal's group commit ([ADR-005](adr/ADR-005-journal-group-commit.md)), losing a few milliseconds of counter events is acceptable for risk counters.
- Strongly consistent counters across regions (§12).

---

## 3. Partitioning: which machine owns which key

### 3.1 The words we need

| Word | Meaning here |
|---|---|
| **Node** | One machine (one Prahari process). |
| **Partition** | A fixed slice of all keys. There are many more partitions than nodes. |
| **Partition map** | A small table: partition number → which node is its primary, which is its replica. |
| **Control plane** | A small, highly reliable service that stores the partition map and other cluster-wide settings. Usually a consensus store such as etcd or ZooKeeper (they keep several copies and agree on every change). |

### 3.2 Two ways to split keys

**Option A: consistent hashing.** Imagine a clock face. Each node is placed at a few points on it. Each key is hashed to a point, and it belongs to the next node clockwise. Adding a node only moves the keys between it and its neighbour.

**Option B: a fixed partition map (chosen).** Hash every key into one of **P = 1,024 partitions**: `partition = Long.remainderUnsigned(hash, 1024)`. P never changes. A separate map says which node owns each partition. Adding a node means moving some whole partitions to it.

| | Consistent hashing | Fixed partition map |
|---|---|---|
| Moving data | Keys move in ranges you don't directly control | Whole partitions move, one at a time, by explicit decision |
| Balancing load | Needs "virtual nodes" to even out | Just reassign partitions; easy to move a hot partition alone |
| Ordering and replay | A key's "owner" is fuzzy during changes | Each partition has its own sequence number and its own log (§9). Move the partition, move its log. |
| Simplicity | More moving parts | A 1,024-row table |

**Why the fixed map:** Prahari's exact-replay trick depends on knowing the order of events for a group of keys ([03 Design doc](03-design-doc.md) §8). A fixed partition is a natural unit for that order. It is also the unit we copy, move and rebuild. This is the same idea Kafka uses for topic partitions and Redis Cluster uses for hash slots.

**Why 1,024:** enough to spread evenly over up to about 100 nodes (about 10 partitions each), and small enough that the whole map fits in a few kilobytes. The partition count becomes part of the data format, like the key hash ([06](06-data-and-storage.md) §3.5), so it is chosen once.

### 3.3 Partitions are not threads

In V1, a **shard** is two things at once: a slice of keys, and the thread that owns it. With many machines, those two ideas must separate:

- A **partition** is the unit of **data**: ownership, ordering (`partitionSeq`, the multi-node version of `shardSeq`), replication and movement.
- A **shard thread** is the unit of **execution** on one node. Each node runs a few shard threads, and each thread owns several partitions (partition `p` → local thread `p mod threads`).

The sequence number must belong to the partition, not the thread, because a partition can move to another node with different threads, and its event order must stay intact.

---

## 4. Co-locating keys to cut fan-out

### 4.1 The routing key

Each counter key gets a **routing key**: the ID used to choose its partition. Choosing it well means fewer machines per decision.

| Counter key | Routing key | Lives on |
|---|---|---|
| `USER:U123` | `U123` | The user's partition |
| `PAIR:U123→P9` | `U123` (the user, not the pair) | The user's partition |
| `PAYEE:P9` | `P9` | The payee's partition |
| `DEVICE:D77` | `D77` | The device's partition |

**Pairs go with the user.** A pair counter is only ever read together with its user's counters, so putting it on the user's partition is free.

**Devices go by device ID.** A counter like "how many payments came from this device, from *any* account" needs every user's events for that device in one place, so device keys are routed by device ID. This is common for account-takeover detection, where one fraudster's phone logs into many accounts. The [design doc](03-design-doc.md) §17 makes the same choice for shards: only `user` and `pair` keys go on the user's shard. So a decision touches **3 partitions**: the user's (with pairs), the payee's and the device's.

### 4.2 Fan-out per decision

| Setup | Places touched per decision |
|---|---|
| V1, one machine | 2 to 4 shards (threads), all in one process |
| Multi-node, no co-location | Up to 4 partitions, often on 4 different nodes |
| **Multi-node, pairs with users (this design)** | **Up to 3 partitions**: user (incl. pair), payee, device. One of them is local (§5), so **at most 2 network calls**. |

---

## 5. Routing: who receives the request

Three options:

| Option | How it works | Hops before counters are read | Notes |
|---|---|---|---|
| **Router tier** | A separate stateless "gateway" service receives every request, then calls the partition nodes. | Client → gateway → partition nodes (2 network legs in series) | Simple. Gateways scale on their own. But every counter is remote, and it is one more service to run. |
| **Dumb client, any node** | A load balancer sends the request to a random node, which acts as coordinator. | Client → random node → other partition nodes | No local data, most calls remote. |
| **Smart client to the user's owner (chosen)** | A small client library holds a cached copy of the partition map and sends the request straight to the primary of the user's partition. That node **coordinates**: it reads the user and pair counters locally and calls the payee's and device's nodes. | Client → user's node → at most 2 remote calls, in parallel | Fewest network calls. The client library must refresh its map. |

**What if the client's map is stale?** Every node accepts any request. If it isn't the user's owner, it forwards the request once to the right node and tells the client "your map is old" (with the current map epoch, §7.3). The client refreshes. A forwarded request costs one extra hop; correctness is unaffected.

**Why the user's owner coordinates:** the user's partition holds the most counters (user + pair), and the idempotency cache can live there too (§11). Retries of a request carry the same user ID, so they arrive at the same node.

```mermaid
flowchart LR
    C[Payment service<br/>+ Prahari client library] -- "decide(U123 → P9)" --> N1
    subgraph N1["Node 1: owns U123's partition (coordinator)"]
        H[Request handler] --> L[Local partition:<br/>USER U123, PAIR U123→P9]
        H --> RS[(Rule set v42)]
    end
    H -- "ReadAndAdd PAYEE P9" --> N2["Node 2: owns P9's partition"]
    H -- "ReadAndAdd DEVICE D77" --> N3["Node 3: owns D77's partition"]
    N2 -- "values + partitionSeq" --> H
    N3 -- "values + partitionSeq" --> H
    H -- "decision" --> C
```

---

## 6. Scatter-gather across machines, and its latency cost

### 6.1 The budget

On one machine, sending a message to a shard and getting a reply takes microseconds. Across a network inside one data centre, a round trip is typically a few hundred microseconds (rule of thumb; measure before trusting it).

| Step | One machine (V1) | Multi-node (rough) |
|---|---|---|
| Client → Prahari | ~0.2–0.5 ms | Same |
| Local counters | ~µs | ~µs |
| Remote counters (2 calls, sent in parallel) | none | ~0.2–0.5 ms, the *slower* of the two |
| Rules + reply | ~µs | ~µs |
| **Typical total** | **< 1 ms** | **~1 ms** |

The typical case is fine. The **tail** is the real cost.

### 6.2 Why fan-out hurts the tail

Waiting for several calls means waiting for the **slowest** one. Say each remote call has a 1% chance of being slow. With one call, 1% of decisions are slow. With 3 parallel calls, the chance at least one is slow is `1 − 0.99³ ≈ 3%`. So **yesterday's p99 becomes today's p97**. More fan-out, worse tail. This is why co-location (§4) matters so much.

### 6.3 What we do about it

| Technique | How | Notes |
|---|---|---|
| **Co-location** | Pairs with users (§4) | Removes one call outright. |
| **Parallel calls** | Send all remote calls at once, never one after another | Total ≈ slowest call, not the sum. |
| **Deadline propagation** | Each remote call carries "you have X ms left" (gRPC deadlines do this). A node that receives an already-expired call skips it. | No wasted work after the caller gave up. |
| **Batching per node** | If two keys for one decision live on the same remote node, send one message | Fewer calls. |
| **Long-lived connections** | gRPC channels stay open between nodes | No connection setup per request. |
| **No hedged requests for counters** | A "hedged request" sends a duplicate call to a second copy if the first is slow. We can't, because "read then add" is a **write**: sending it twice would count the event twice. | Hedging would be fine for read-only facts. |
| **Fallback, as today** | If a remote call misses the deadline, the decision falls back ([03 Design doc](03-design-doc.md) §11) | The time limit is still the hard guarantee. |

**A remote call that times out may still be applied.** Exactly like a late shard reply on one machine ([03 Design doc](03-design-doc.md) §11), the attempt did happen, so counting it is correct. The remote node logs the event in its partition log with its `partitionSeq`, so replay stays exact even though the coordinator never saw the reply.

---

## 7. Replication and failover

### 7.1 Primary and replica

Every partition has one **primary** (applies events, answers requests) and one **replica** (a warm copy on a different node). Each node is primary for some partitions and replica for others, so no machine sits idle.

### 7.2 How replicas stay identical: the replay trick again

This is the best part of the design, and it comes for free from V1.

The primary handles events for a partition in order and gives each one a `partitionSeq`. It sends the same stream of events to the replica. The replica applies them **in `partitionSeq` order**, using the same code as recompute ([06](06-data-and-storage.md) §3.10). Counter updates are **deterministic** (same events in the same order → same state). So the replica ends up with exactly the same counters, bucket for bucket.

Engineers call this **state machine replication**: instead of copying the data, copy the ordered list of changes and let each copy apply them. V1's exact-replay design is what makes it work.

```mermaid
sequenceDiagram
    participant Co as Coordinator
    participant P as Primary (partition 517)
    participant R as Replica (partition 517)
    Co->>P: ReadAndAdd(PAYEE P9, event)
    P->>P: read values, apply event,<br/>partitionSeq = 90,211
    P-->>Co: values + partitionSeq
    P--)R: event 90,211 (async, batched every ~1 ms)
    R->>R: apply in partitionSeq order
```

### 7.3 Async or sync?

| | **Async (chosen)** | Sync |
|---|---|---|
| How | Primary replies first, then ships events to the replica in small batches | Primary waits for the replica to confirm before replying |
| Latency cost | None | One extra round trip per call |
| Lost on failover | Events not yet shipped (normally ~1 ms) | Nothing |

**Async**, for the same reason as the journal's group commit: risk counters are approximate, and losing a millisecond of events on a rare failover is a fair price for not slowing every request. Replica lag is a metric with an alert (for example above 50 ms). Sync stays available as a per-cluster setting if a future use case needs it.

### 7.4 Failover, and preventing two primaries

1. Each primary holds a **lease** from the control plane: "you are primary for partition 517 until time T." It renews the lease every second; leases last 3 seconds.
2. If the primary stops renewing (crashed, or cut off by the network), the lease runs out. The control plane promotes the replica and increases the partition's **epoch** number (a counter that goes up on every ownership change).
3. **Fencing:** every request to a partition carries the epoch the sender believes in. A node rejects requests with an old epoch. A primary that is cut off also stops serving by itself when its own lease expires (measured with its monotonic clock, [07](07-failure-modes.md) §12). So two primaries can never both accept writes. That situation is called **split brain**, and fencing is the standard defence.
4. During the gap (up to the lease length), requests touching that partition time out and get the **fallback**. That is exactly what happens on one machine when a shard stalls ([07](07-failure-modes.md) FM-SHD-2).
5. A new replica is then built for the partition (§7.5).

### 7.5 Building a new replica

A new replica doesn't need a stop-the-world copy. It uses V2's recovery path ([06](06-data-and-storage.md) §6):

1. Take the partition's latest **snapshot** (labelled with `partitionSeq = S`).
2. Load it.
3. Read the partition's log from `S + 1` onwards and apply events in order until caught up.
4. Report "in sync" to the control plane.

---

## 8. Adding a node: moving partitions without downtime

When a new node joins, the control plane picks some partitions to move to it, one or a few at a time.

```mermaid
sequenceDiagram
    participant CP as Control plane
    participant A as Old owner (node A)
    participant B as New owner (node B)
    participant C as Coordinators
    CP->>B: prepare to take partition 517
    A->>B: latest snapshot of 517 (partitionSeq S)
    B->>B: load snapshot
    loop catch up
        A->>B: log events after S
        B->>B: apply in order
    end
    Note over A,B: B is now only milliseconds behind A
    CP->>A: freeze 517
    A->>A: stop accepting 517 requests<br/>("moved, retry")
    A->>B: last events up to final seq F
    B->>B: apply up to F
    CP->>CP: map: 517 → B, epoch + 1
    CP-->>C: new map
    C->>B: requests for 517 (new epoch)
```

**In words:**

1. **Copy in the background.** B loads A's snapshot of the partition, then follows A's log to catch up. Traffic keeps flowing to A the whole time.
2. **Short freeze.** When B is only milliseconds behind, A stops accepting requests for that partition and answers "moved, retry". A sends the last few events to B.
3. **Switch.** The control plane updates the map with a new epoch. Coordinators retry on B.
4. **Cost.** Only requests touching that one partition are affected, only during the freeze (milliseconds), and they can retry within their deadline or fall back.

This is why fixed partitions help (§3.2): we never rehash keys. We move whole partitions, each with its own ordered log.

The idempotency entries for users in the moved partition go with it: B rebuilds them from the last 10 minutes of the decision log (§9), just like recovery does on one machine (FR-13).

---

## 9. The journal becomes per-partition (or Kafka)

### 9.1 Why one journal per machine stops working

On one machine, one journal file holds everything, and recompute splits it by `shardId` ([06](06-data-and-storage.md) §3.10). With many machines:

- A partition moves between machines, so its history must be movable on its own.
- A replica needs exactly one partition's events, in order.
- Recovery and back-tests want to process partitions independently and in parallel.

### 9.2 Two kinds of log

| Log | What's in it | Partitioned by | Used for |
|---|---|---|---|
| **Partition event log** | One entry per counter event: `partitionSeq`, keys, amount, payer hash, checkpoint, receive time, rule-set version | The counter's partition | Replication, moving partitions, recovery, recompute |
| **Decision log** | One entry per decision, from the coordinator: request, facts, the list of `(partition, partitionSeq)` pairs, rule-set version, profile version, action, reasons, shadow matches, latency | The user's partition | Explaining decisions, facts replay, back-test reports, idempotency rebuild |

On one machine both live in the single `DECISION` record. With many machines a decision spans partitions, so it is split into the two kinds.

### 9.3 Local files or Kafka?

| | Per-partition local files | **Kafka (recommended)** |
|---|---|---|
| What it is | Today's segment files, one directory per partition, shipped to replicas by our own code | A Kafka topic per log type, with P = 1,024 partitions using the same partition function |
| Replication of the log | We build it | Built in |
| Retention, deletion | We build it (the sweeper) | Built in, per topic |
| Replay for back-tests | Read files; must find the right node | Any consumer can read any partition from any offset |
| Fencing an old primary | Epochs, our own code | Kafka's transactional producer IDs fence a "zombie" producer |
| Latency | Lowest | We **don't wait** for Kafka on the request path: events are produced asynchronously, like today's group commit. So no added latency, same crash window. |
| Extra system to run | No | Yes (but V2 already runs Kafka for outcomes) |

**Recommendation: Kafka**, once there is more than one machine. On one machine, a local file is the fastest and simplest durable log, which is why V1 uses one ([03 Design doc](03-design-doc.md) §9). With many machines, the hard parts (replication, retention, replay from anywhere) are exactly what Kafka already does. The message format stays the same hand-written binary layout ([06](06-data-and-storage.md) §3.5), so readers barely change.

A neat result: with Kafka, a replica is just a **consumer** of its partition's event topic. Promoting it means it stops consuming and starts accepting requests, beginning from the last `partitionSeq` it applied.

---

## 10. Distributing rule sets and profiles

### 10.1 The rule-set version problem

On one machine, a publish is one `AtomicReference.set()`, and every later request sees the new version (FR-34). With 10 coordinators, there is no single reference. The design must answer: **how do all nodes end up using the same version, and what happens in between?**

First, an honest fact: **"every node switches at the same instant" is impossible** without coordinating on every single request (each request would have to ask a central service "which version?", adding latency and a single point of failure). Clocks on different machines also differ by a few milliseconds.

So the design guarantees three weaker, achievable things:

1. **Each decision still uses exactly one rule set** and records its version (FR-5, FR-4). This is local to the coordinator and works exactly as today.
2. **A version only goes active if every node has successfully prepared it.** All or nothing, like FR-33 on one machine.
3. **All nodes switch within a small, known window** around an agreed activation time.

### 10.2 The approach: prepare, then activate at an agreed time

```mermaid
sequenceDiagram
    participant Adm as Admin API
    participant PG as Postgres
    participant CP as Control plane
    participant N as Every node
    Adm->>PG: compile + save rule set v42 (as today)
    Adm->>CP: pending = v42
    CP-->>N: notify: pending v42
    N->>PG: load v42
    N->>N: compile, build feature plan,<br/>pre-allocate new counter columns
    N->>CP: READY v42
    Note over CP: all nodes READY within 30 s?
    CP-->>N: activate v42 at T = now + 2 s
    N->>N: when receive clock reaches T:<br/>AtomicReference.set(v42)
```

1. **Publish** compiles and saves the rule set in Postgres, exactly as today.
2. **Prepare.** The control plane announces "pending: v42". Every node loads it, compiles it, and pre-allocates any new counter columns ([06](06-data-and-storage.md) §4.4). Each node reports `READY v42`, or an error.
3. **Activate.** When every node is ready, the control plane sets "active: v42 at time T", with T about 2 seconds ahead (far larger than clock differences). Each node swaps at T by its own clock.
4. **Abort.** If any node fails or doesn't answer within 30 seconds, the control plane cancels v42. No node ever activates it. The old version stays active everywhere.
5. **Late joiners.** A node that was down reads "active: v42" from the control plane when it starts, before it takes traffic.
6. **Rollback** is the same path with an older rule set's rules (published as a new version, as on one machine).

Near T, two coordinators might decide two requests a few milliseconds apart with v41 and v42. Each decision is still single-version and labelled, so replay and back-tests stay exact.

**Partition nodes need no extra coordination.** Each `ReadAndAdd` call carries the coordinator's rule-set version. A partition switches its counter layout at the first event with a higher version, exactly as a shard does on one machine ([06](06-data-and-storage.md) §4.4). The replica applies the same rule to the same event stream, so its layout switches at the same point too.

### 10.3 Profiles

Profiles are per user and per payee, so they are **partitioned like counters**: a user's profile lives on the user's partition, a payee's on the payee's.

- The `ReadAndAdd` reply already goes back to the coordinator, so it can carry the profile fields too. **No extra network call** for profiles.
- Each node loads only the profile rows for partitions it owns. The profile tables get a `partition_id` column, filled by the batch writer with the same hash function, and an index on `(profile_version, partition_id)`.
- **Version agreement works like rule sets:** "pending profile version K" → every node loads its slice and reports ready → "activate K at T". If any node fails, K is not activated anywhere (FR-23 at cluster scale). Every decision records the profile version it used (FR-24).
- When a partition moves, the new owner loads that partition's slice of the active profile version from Postgres.

---

## 11. Idempotency across nodes

- The idempotency cache lives on the **coordinator**, which is the user's partition owner. A caller's retry has the same user ID, so it reaches the same node, and the local cache works exactly as today (FR-11, FR-12).
- When the user's partition moves or fails over, the new owner rebuilds the cache for that partition from the last 10 minutes of the decision log (FR-13).
- **Known gap:** a buggy caller that reuses a `requestId` with a *different user ID* lands on a different node, so the "same key, different payload" check ([07](07-failure-modes.md) FM-REQ-2) can't see it. Catching that would need a cluster-wide `requestId` index, which isn't worth its cost here.

---

## 12. Multi-region notes

Running in more than one geographic region adds a hard limit: a round trip between regions takes tens of milliseconds, **more than the whole 20 ms time limit**. So:

1. **No cross-region call on the decision path. Ever.**
2. **Each user has a home region.** All their decisions are made there, so their user and pair counters live there.
3. **Payee counters are the hard part.** A money mule receives from users in many regions. Each region keeps its own payee counters and sends **bucket deltas** to other regions asynchronously, every second or so. Counts and sums simply add. Distinct sets merge by union, which costs more, so this may be limited to payees flagged as risky. Result: a payee's counters include other regions' activity with a delay of a few seconds. That's acceptable for a mule pattern that builds over an hour.
4. **Region failure.** Each region's logs are replicated asynchronously to a partner region. If a region dies, its users are re-homed to the partner, and their counters are rebuilt from the replicated logs, losing the last few seconds.
5. **Rule sets are published globally but activated region by region**, using the same prepare/activate protocol per region. This doubles as a safe rollout: activate in one region, watch, then the rest.
6. **Data residency.** Some countries require payment data to stay inside the country. The home-region mapping is also where that rule is enforced.

---

## 13. What would change in the code

| Area | Today (one machine) | Multi-node |
|---|---|---|
| **Sequencer** | One global `AtomicLong`; decision ID = global seq ([06](06-data-and-storage.md) §3.5) | No global counter. Decision ID = (node ID, node-local sequence). Ordering for "never-live" counters during recompute uses (receive time, node ID, local seq). |
| **Shard / `shardSeq`** | Shard = slice of keys + thread | Partition (data, `partitionSeq`) separated from shard thread (execution) (§3.3). |
| **Feature planner** | Groups keys by shard | Groups keys by partition, then by node using the partition map. |
| **Scatter-gather** | Messages on in-process queues | Local partitions: same queues. Remote: a new internal gRPC service `PartitionService.ReadAndAdd`, batched per node, with deadline and epoch. |
| **Journal writer** | One writer, one file series | Partition event log + decision log, produced to Kafka asynchronously (§9). |
| **Recompute** | Per-shard streams ordered by `shardSeq` | Same algorithm, per-partition streams ordered by `partitionSeq`, and partitions can run in parallel. |
| **Recovery** | Whole process replays, then opens the port | Per partition: snapshot + log tail. A node serves each partition as soon as it is ready. |
| **Rule-set holder** | `AtomicReference`, set on publish | Same reference, set by the prepare/activate protocol (§10.2). |
| **Profile store** | All profiles in one process | Each node holds its partitions' slice; profile fields return with counter replies (§10.3). |
| **Idempotency cache** | One Caffeine cache | One per coordinator; rebuilt per partition on takeover (§11). |
| **Admin API and back-tests** | Inside the decision process | A separate control-plane service; back-tests run on their own machines reading the logs, so they can never compete with live CPU ([07](07-failure-modes.md) FM-BT-1 disappears). |
| **Configuration** | Static file | Node identity, partition map with epochs, leases, all from the control plane. |
| **Metrics** | Per process | Per node and per partition, plus replication lag, map epoch, forwarded requests, cross-node call latency. |

**Cheap things V1 can do now to keep this door open** (suggestions only, not requirements):

- Put "send a read-and-add to the owner of these keys" behind one interface in `prahari-core`, so a remote version can be plugged in later.
- Keep shard IDs 16-bit and key hashes frozen in the file formats (already done in [06](06-data-and-storage.md)).
- Keep the receive time and rule-set version on every shard message (already done).

---

## 14. Interview talking points

Short answers to questions a system-design interviewer is likely to ask about Prahari. Each one points back to the section with the detail.

**Q: Your engine runs on one machine. How would you scale it to 100 million users?**
Split counters into 1,024 fixed partitions by hashing the key, and spread partitions across machines with a partition map. Pair counters go with their user, so a decision touches at most 3 partitions, one of them local. At about 3.3 KB per user, that's roughly 330 GB, so around 9 primaries plus replicas. (§1, §3, §4)

**Q: Why a fixed partition map and not consistent hashing?**
Each partition has its own event order and its own log. Moving a partition means moving one ordered log, which keeps exact replay intact. Balancing is just reassigning partitions, and a hot partition can be moved alone. (§3.2)

**Q: What does fan-out do to latency?**
You wait for the slowest call. With a 1% slow rate per call and 3 calls, about 3% of decisions are slow, so p99 gets worse. I cut fan-out by co-locating pairs with users, send calls in parallel, propagate deadlines, and keep the fallback as the hard guarantee. (§6)

**Q: Why not hedge slow requests?**
"Read then add" is a write. Sending it twice would count the event twice. Hedging only works for read-only data. (§6.3)

**Q: How do you keep a replica identical to the primary?**
State machine replication. The primary numbers each partition's events with `partitionSeq`; the replica applies them in that order. Counter updates are deterministic, so the states match exactly. It's the same property that makes my single-machine replay exact. (§7.2)

**Q: What do you lose when a primary dies?**
With async replication, the events not yet shipped: normally about a millisecond. Requests to that partition fall back for up to the lease time (about 3 s), then the replica takes over. Same philosophy as group commit: risk counters tolerate tiny losses; payments must never wait. (§7.3, §7.4)

**Q: How do you prevent split brain?**
Leases plus epochs. A primary serves only while its lease is valid, measured by its own monotonic clock. Every ownership change bumps the epoch, and nodes reject requests carrying an old epoch. (§7.4)

**Q: How do you add a machine without downtime?**
Move partitions one at a time: copy a snapshot, catch up from the log while traffic continues, freeze that one partition for milliseconds, send the tail, flip the map with a new epoch. (§8)

**Q: How do all nodes agree on the rule-set version?**
They can't switch at the same instant without per-request coordination, so I don't promise that. I promise: every decision uses one version and records it; a version activates only if every node prepared it; and nodes switch within a small window at an agreed time T. Partition nodes follow automatically because every call carries the version. (§10)

**Q: Would you keep your journal files or use Kafka?**
On one machine, a local file is fastest and simplest. With many machines, I'd move to Kafka with the same partitioning, because replication, retention and replay-from-anywhere are what Kafka already does. I'd still produce asynchronously so the request path doesn't wait. (§9)

**Q: Why not just use Redis Cluster for the counters?**
Every counter read would become a network call, which adds directly to payment latency. That's the core tradeoff, and my benchmark measures it against Redis ([ADR-002](adr/ADR-002-in-memory-counters.md)). Keeping counters in the process that owns the partition removes that hop for the local keys.

**Q: What about multiple regions?**
No cross-region calls on the decision path, because one round trip costs more than the whole time limit. Users have a home region. Payee counters are shared between regions by sending bucket deltas asynchronously, accepting a few seconds of staleness. (§12)

**Q: What would you build first?**
Replication, before partitioning. For a risk engine, availability hurts first: one machine dying means every payment falls back. A primary plus a replica fixes that without any routing changes. Partitioning comes when memory or CPU runs out.

---

## 15. What building Version 2 taught this design

This design was written before the code. Building one machine to the end showed where it was right, and what it had overlooked.

| Topic | What this design says | What is known now |
|---|---|---|
| **What a replica receives** | "The same stream of events" (§7.2), and it means payments | **Not enough.** Since Version 2, four more things change counters and have a sequence number: outcomes that come later, the sums that the parts of a split payee exchange, the values that a backfill adds, and the rule-set change that creates or drops counters. A replica that gets only payments is wrong. It must get *every* numbered event of its partition. Recovery had to learn the same, event by event. |
| **Building a new replica** | Snapshot, then the log from there on (§7.5) | **It works on one machine.** The counters of 200,000 users and a day of 5 million decisions are back in 0.95 s from snapshots, instead of 24 s from the whole journal ([09](09-benchmark-plan.md) entry 31). Copying the snapshot over the network comes on top. |
| **Memory** | About 3.3 KB per user (§1) | Measured: 710 MB for 200,000 users with ten rules, so about **3.6 KB** per user, payees and devices included. The estimate holds. |
| **Co-locating pairs with users** | Fewer places per decision (§4) | Measured on one machine: 2.98 shards per decision became 2.44, but the latency hardly changed ([09](09-benchmark-plan.md), Experiment 8). Inside one process a message costs almost nothing. Across machines each saved place is a saved network call, so the reason stays, but the measurement doesn't prove it. |
| **Hot partitions** | Move a hot partition to a quiet machine (§3.2) | Moving doesn't help if a single payee is the problem. A split payee ([ADR-013](adr/ADR-013-split-payees-exchange-sums.md)) does, but its parts tell each other their sums 100 times per second. Between machines that would be network traffic, and one lost message must not make a part wrong. The parts of a payee should therefore stay on one machine, or exchange totals instead of differences. |
| **Backfill** | Not mentioned | A new counter is filled from the journal ([ADR-014](adr/ADR-014-backfill-adds-what-is-missing.md)). With a log per partition, each partition can do that for itself, but only for the keys that it owns, and a move (§8) must not start in the middle of it. |
| **The blocklist** | Not mentioned | It sits next to the profiles, in one process. It needs the same treatment as profiles (§10.3), and an entry must reach all machines within seconds. |
| **What to build first** | Replication, before partitioning (§14) | Still right. The numbers make it clearer: one laptop answers 5,000 requests per second while its shards are nearly idle, so speed is not the reason for a second machine. The reason is that one machine can die. |

**What nobody has tested:** leases, epochs, moving a partition and activating a rule set on all machines at once. These are the parts where systems usually break. Before any of it is built, it belongs into a simulation like the one of the crash tests ([08](08-test-plan.md)): random delays, lost messages and dead machines, repeatable from a seed.

---

## Decisions made in this document

1. **Fixed partition map with P = 1,024 partitions**, not consistent hashing. Partition = `Long.remainderUnsigned(keyHash, 1024)`. P is frozen as part of the data format (§3.2).
2. **Partitions and threads are separated**: the sequence number belongs to the partition (`partitionSeq`), and each node maps partitions onto its own shard threads (§3.3).
3. **Pair keys are routed by user ID; device keys by device ID** (because cross-user device counters need every user's events in one place), matching the design doc's §17 (§4.1).
4. **Smart-client routing to the user's partition owner, which coordinates the decision.** Any node accepts and forwards once if the client's map is stale (§5).
5. **No hedged requests for read-then-add calls**, because they are writes (§6.3).
6. **One replica per partition, async replication** of the ordered event stream; sync is a setting, not the default (§7.3).
7. **Leases (3 s, renewed every 1 s) plus epochs for failover and fencing** (§7.4).
8. **Partitions move by snapshot + log catch-up + a short per-partition freeze** (§8).
9. **The journal splits into a partition event log and a decision log, recommended to live in Kafka** once there is more than one machine, produced asynchronously, keeping the same binary record format (§9).
10. **Rule sets and profiles use a prepare-then-activate-at-time-T protocol** through the control plane: all nodes must prepare successfully or the version is cancelled; activation is about 2 s ahead; preparation times out after 30 s (§10.2, §10.3).
11. **Profiles are partitioned with their counters** and returned in the same reply; profile tables would gain a `partition_id` column (§10.3).
12. **Idempotency stays on the user's coordinator**; a `requestId` reused with a different user ID is a known, accepted gap (§11).
13. **Multi-region: home region per user, no cross-region calls on the decision path, async payee-delta exchange** (§12).
14. **Build order if this were ever built: replication first, partitioning second** (§14).
