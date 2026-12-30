# Glossary

> **What is this document?**
> Plain-English meanings of every term used in the Prahari docs. When a doc uses a word you don't know, look here.

---

## The domain (payments and fraud)

| Term | Meaning |
|---|---|
| **Payment service / caller** | The system that asks Prahari "is this OK?" before moving money. In this project it's the simulator (later, the Hisaab project). |
| **Payer** | The person sending money. |
| **Payee** | The person or merchant receiving money. |
| **Device** | The phone or computer the request came from, identified by a device ID. |
| **Fraud** | A payment the real account owner didn't intend, or one that moves stolen money. |
| **Account takeover (ATO)** | A fraudster gets into someone else's account and drains it, usually from a new device. |
| **Money mule** | An account used to collect stolen money, often receiving payments from many different people in a short time. |
| **Card testing** | A fraudster makes many tiny payments to find out which stolen cards or accounts work. |
| **Friction** | Anything that slows a user down, like asking for an OTP. Some friction stops fraud; too much annoys honest users. |
| **False positive** | Prahari flags an honest payment as risky. Costs a customer's trust. |
| **False negative** | Prahari lets a fraudulent payment through. Costs money. |
| **Chargeback** | A customer disputes a payment with their bank and the money is pulled back, often days later. |

## Prahari's own terms

| Term | Meaning |
|---|---|
| **Decision** | Prahari's answer to one request: `ALLOW`, `CHALLENGE`, `REVIEW` or `BLOCK`, plus reasons. |
| **ALLOW** | Let the payment go through. |
| **CHALLENGE** | Ask the user to prove it's them (for example an OTP) before continuing. |
| **REVIEW** | Hold the payment for a human analyst to look at. |
| **BLOCK** | Stop the payment. |
| **Reason code** | The IDs of the rules that caused the decision, so anyone can see *why*. |
| **Checkpoint** | A moment when Prahari is asked to check something. V1 has two: `PAYMENT` (sending money) and `ADD_PAYEE` (adding a new person to pay). |
| **Rule** | One if-then statement written by a fraud analyst, for example "if the amount is over ₹10,000 and the device is new, then CHALLENGE". |
| **Rule set** | All the rules that are active at one moment, compiled together and given a version number. Prahari uses exactly one rule set per decision. |
| **Rule language / DSL** | The small, safe language rules are written in. DSL means "domain-specific language": a language made for one job. |
| **Compile (a rule)** | Turn rule text into a ready-to-run Java object once, so requests never have to read rule text. |
| **Rule mode** | Where a rule is in its life: `DRAFT` (being written), `SHADOW` (running silently), `LIVE` (affecting users), `DISABLED`. |
| **Shadow mode** | A rule runs on real traffic but only *logs* what it would have done. Users aren't affected. |
| **Hot reload / hot swap** | Replacing the active rule set while the system keeps running, with no restart. |
| **Rollout** | Turning a rule on for a percentage of users first (1% → 10% → 100%), or for one segment only. |
| **Feature / fact** | One piece of information a rule looks at: the payment amount, "is the device new?", "payments in the last hour". |
| **Counter** | A running tally over a time window, for example "number of payments by this user in the last hour". |
| **Window** | The time span a counter covers: last 1 minute, 1 hour or 24 hours. |
| **Bucket** | A counter window is split into small time slices called buckets. Old buckets are thrown away as time moves on. |
| **Pair counter** | A counter for a combination, like "payments from *this user* to *this payee*". |
| **Distinct counter** | Counts *different* things, like "how many different payers sent money to this payee". |
| **Profile** | Slow-changing facts about a user or payee (account age, biggest payment in 30 days), refreshed once a night. |
| **Time limit / deadline** | The maximum time Prahari may take to answer. If it runs out, it uses the fallback. |
| **Fallback** | The safe default answer when Prahari can't decide in time: small amounts are allowed, large ones go to review. |
| **Load shedding** | When overloaded, giving the fallback answer immediately instead of queueing work forever. |
| **Journal** | An append-only file where every decision and its facts are written down, like a diary. |
| **Replay** | Reading the journal and running decisions again. |
| **Back-testing** | Replaying past traffic against a *new* rule to see what it would have caught. |
| **Backfill** | Filling a new counter with what it missed before it existed, from the journal, so its rule works from the first minute. |
| **Recompute** | Rebuilding all counters from scratch by replaying the journal. Used for back-testing and crash recovery. |
| **Snapshot** | A saved copy of all counters at one moment, so crash recovery doesn't have to replay a whole day. |
| **Outcome** | What became of a payment after Prahari's answer: it succeeded, it failed, the money was taken back, or it was confirmed as fraud. |
| **Outcome feed** | The Kafka topic that tells Prahari the outcomes. |
| **Chargeback** | A payment that the customer took back later, for example because they never made it. |
| **Blocklist** | Devices and payees that took part in a confirmed fraud. |
| **Event time / receive time** | When something happened, and when Prahari heard of it. For a late event they are hours apart. |
| **Dead letter queue** | A topic for messages that nobody could use, so that a human can look at them and the others don't have to wait. |
| **Simulator** | Prahari's fake-traffic generator: honest users and fraudsters, each labelled so we know the truth. |
| **Label** | The ground truth for a simulated request: was it actually fraud or honest? Used only for measuring, never sent to the engine. |

## Engineering terms

| Term | Meaning |
|---|---|
| **Latency** | How long one request takes. |
| **Throughput** | How many requests per second the system handles. |
| **p50 / p99 / p99.9** | Percentiles. "p99 = 3 ms" means 99% of requests finish within 3 ms and 1% take longer. p50 is the typical request; p99 and p99.9 show the slow ones that users actually notice. |
| **Tail latency** | The slowest requests (p99 and above). |
| **Coordinated omission** | A common benchmarking mistake: when the system stalls, a naive load tool also stops sending, so the stall is hidden. We avoid it by timing each request from when it *should* have been sent. |
| **Thread** | One line of execution inside a program. Many threads run at once. |
| **Shard** | One slice of the data. Prahari splits all counters into N shards by hashing their key. |
| **Owner thread** | Each shard has exactly one thread allowed to change it. No other thread touches its data, so no locks are needed. |
| **Lock / lock-free** | A lock lets only one thread into a piece of code at a time. Lock-free designs avoid locks to avoid waiting. |
| **Queue / ring buffer** | A line of messages between threads. A ring buffer is a fixed-size queue stored in an array that wraps around. |
| **MPSC queue** | "Multi-producer, single-consumer": many threads put messages in, one thread takes them out. Exactly what each shard needs. |
| **Scatter-gather** | Send requests to several places at once (scatter), then wait for all the answers (gather). |
| **Sequence number** | A number that goes up by one for every event, so order can be reconstructed later. |
| **Deterministic** | Same input always gives exactly the same output. Required for honest replay. |
| **Point-in-time correct** | When replaying the past, use only what was known *at that moment*, never later information. |
| **Atomic** | Happens all at once or not at all; nobody can see it half-done. |
| **fsync** | Telling the operating system "really write this to disk now". Slow but durable. |
| **Group commit** | Collecting many journal records and doing one fsync for all of them, instead of one per record. |
| **CRC / checksum** | A small number computed from data, used to detect a corrupted or half-written record. |
| **Idempotency** | Doing the same request twice has the same effect as doing it once. If the caller retries, counters must not double-count. |
| **Hot key** | One key (like a giant merchant) receiving far more traffic than others, overloading its shard. |
| **Split payee** | A hot payee whose counters exist once on every shard. A payment uses one of these parts; every 10 ms the parts tell each other what they counted. |
| **Space-Saving** | A way to find the most frequent keys with a small table of fixed size: a new key takes the place, and the count, of the least frequent one. |
| **Allocation-free** | Code that creates no new Java objects while running, so the garbage collector has nothing to clean up and doesn't pause. |
| **GC (garbage collector)** | The part of Java that frees memory from objects no longer used. It can pause the program. |
| **gRPC** | A fast way for services to call each other, using binary messages defined in `.proto` files. |
| **REST** | The common web-style API: HTTP + JSON. |
| **Property-based test** | Instead of hand-picked examples, the test generates thousands of random inputs and checks a rule that must always hold. We use jqwik. |
| **JMH** | Java's standard tool for micro-benchmarks (timing small pieces of code correctly). |
| **HdrHistogram** | A library for recording latencies accurately, including the slow tail. |
| **JFR** | Java Flight Recorder: built-in profiler, used to prove the hot path allocates nothing. |
| **ADR** | Architecture Decision Record: a short note saying "we chose X over Y because Z". |
