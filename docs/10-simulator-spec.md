# 10 · Simulator spec

> **What is this document?**
> The design of `prahari-sim`, Prahari's fake-traffic generator. It plays honest users and fraudsters, writes down the truth about every request, generates matching profile history, and drives load at a fixed rate. It is also how we measure which rules catch which fraud.
> This kind of tool is often called a **traffic generator**, **load generator** or **synthetic data generator**, and its design doc a **tool spec** or **component design doc**. Fraud and risk teams also keep **labelled datasets** for testing rules; the simulator is our way of making one, since we have no real data.

| | |
|---|---|
| **Status** | Draft v1 |
| **Owner** | Aira Jena |
| **Last updated** | 2026-12-24 |
| **Related** | [01 Product requirements](01-product-requirements.md#8-fraud-scenarios-the-system-must-catch-simulated) (fraud scenarios), [02 Requirements spec](02-requirements-spec.md) (FR-42, FR-48 to FR-51), [03 Design doc](03-design-doc.md), [08 Test plan](08-test-plan.md), [09 Benchmark plan](09-benchmark-plan.md) |

---

## 1. Purpose, and the one hard rule

The simulator has four jobs:

1. **Be the caller.** Send decision requests to Prahari, like a payment service would (FR-48).
2. **Know the truth.** For every request, record whether it was really fraud or honest. That record is the **label** (FR-49).
3. **Make history.** Generate 30-day profiles for its users and payees, so Prahari's profile facts make sense (FR-50).
4. **Be repeatable.** The same seed always produces the same traffic and labels (FR-51).

### The hard rule: labels are never sent to Prahari

> **Labels never reach Prahari's decision path:** not in the decision request, not in any ID, not in the journal, not in anything a rule can see. (FR-49)

If labels leaked, rules could "cheat", and every detection number would be meaningless. Leaks can be sneaky, so the simulator guards against all of these:

| Possible leak | Guard |
|---|---|
| A label field in the request | The decision request message (the `.proto` in the [API spec](05-api-spec.md)) has no label field. A contract test checks this ([TS-13](08-test-plan.md#411-the-remaining-suites)). |
| The label travelling with the request object inside the simulator | Inside the simulator, each planned request is a pair: `(request, label)`. The sender only ever receives `request`. The label goes to a separate label writer. |
| IDs that give it away | Request IDs are random-looking 128-bit values. Fraudster device IDs, mule account IDs and fraud request IDs come from the **same ID space and format** as honest ones. No `FRAUD_` prefix, no special number ranges. |
| Timing patterns that only exist because of the simulator | None by design, but the end-to-end test also checks that no label or incident ID string appears anywhere in the journal ([TS-14](08-test-plan.md#411-the-remaining-suites)). |

**The one place labels are read:** after a run, a back-test can be given the label file so it can count "frauds caught" (FR-42). The back-test worker opens the label file only to build its report, after all decisions are already made. Labels never enter the live engine, the journal or rule evaluation (D-1).

---

## 2. What the simulator produces

```mermaid
flowchart LR
    CFG[Config + seed] --> POP[Population<br/>users, devices,<br/>payees, merchants]
    POP --> PROF[Profile history<br/>30 days]
    POP --> GEN[Traffic generator<br/>honest + fraud + tricky honest]
    PROF -- COPY --> PG[(Postgres<br/>profiles)]
    GEN -- "request only" --> SEND[Open-model sender]
    GEN -- "label only" --> LAB[labels-*.csv]
    SEND -- gRPC or in-process --> PRAHARI[Prahari]
    SEND --> HIST[latency.hlog]
    CFG --> MAN[run-*.json]
```

**In words:** the config and seed decide the population. From the population we make two things: 30 days of profile history (loaded into Postgres before the run), and a stream of planned requests over time. Each planned request is split: the request goes to the sender, the label goes to the label file. The sender delivers requests to Prahari on schedule and records latency.

---

## 3. Run modes

Speed runs and detection runs need different things. A speed run needs a high request rate. A detection run needs each simulated user to behave like a real person. One population can't give both: realistic users pay a few times a day, so 200,000 realistic users make only about 10 requests per second. So the simulator has two modes (D-2):

| | **`realtime`** | **`fast-forward`** |
|---|---|---|
| How it talks to Prahari | gRPC to a running server (port `9090`) | Runs Prahari's engine **inside the simulator process** |
| Time | Real wall-clock time | Simulated time: Prahari's injectable clock ([design doc §4](03-design-doc.md#4-components)) is set to each request's planned time just before it's sent |
| Speed | Exactly the target rate (`--rate`) | As fast as the engine can go, one request at a time |
| Per-user behaviour | Shapes stay realistic (who pays, amounts, payees, devices), but users are picked more often to hit the target rate | Fully realistic timing per user |
| Same seed gives | Same requests and labels; decisions may differ slightly (real timing, fallbacks) | Same requests, labels **and decisions** |
| Used for | Benchmarks ([09](09-benchmark-plan.md)), end-to-end tests, crash tests | Detection measurement (§11), memory test, generating big journals for recovery tests |

**Why fast-forward works:** Prahari stamps every request with the receive time from its clock, and all counters use that time ([design doc §3](03-design-doc.md#3-one-decision-step-by-step)). If the simulator controls the clock, a full simulated day can run in under a minute and every counter behaves exactly as if the day had really passed.

**Simulated start time:** by default a fast-forward run starts at "now minus the simulated duration", so the journal it writes ends at about the present. A normal Prahari server can then open that journal directory and run back-tests on it (D-3).

**Don't measure detection in `realtime` mode at high rates.** At 1,000 req/s with 200,000 users, each user pays hundreds of times a day, so honest users look like card testers and velocity rules fire constantly. Detection numbers from such a run are meaningless. Latency numbers are fine.

---

## 4. Population model

All sizes are configurable. Defaults are below. Every number here is a starting guess, chosen to be plausible and simple, not taken from real data.

### 4.1 Entities

| Entity | Default count | Notes |
|---|---|---|
| **Users** (payers) | 200,000 | `--users`. Matches NFR-6's 200,000 active users. |
| **Devices** | ~235,000 | Each user has 1 device (85% of users), 2 devices (13%) or 3 devices (2%). |
| **Merchants** | 20,000 | One for every 10 users. Each has a category (below). |
| **Individual payees** | The users themselves | Person-to-person payments go from one user to another. Their category is `P2P`. |
| **Mule accounts** | 500 | Special accounts used only by fraud scenarios. They can both receive and send. They look like normal accounts in every ID and field, except their profile shows a young account (§8). |
| **Fraudster devices** | Created per incident | Brand-new device IDs never used before, drawn from the same ID format as honest devices. |

### 4.2 Merchant categories

| Category | Share of merchants | Typical payment range |
|---|---|---|
| `GROCERY` | 30% | ₹100 – ₹2,500 |
| `FOOD` | 25% | ₹150 – ₹1,000 |
| `FUEL` | 10% | ₹500 – ₹3,000 |
| `UTILITIES` | 5% | ₹300 – ₹5,000 |
| `SHOPPING` (online and retail) | 25% | ₹300 – ₹10,000 |
| `TRAVEL` | 5% | ₹500 – ₹15,000 |
| `P2P` (a person, not a merchant) | — | ₹100 – ₹10,000 |

### 4.3 Merchant popularity

A few merchants get a big share of payments, like a giant online store. Most are small. We use three simple tiers instead of a formula:

| Tier | Merchants | Share of all merchant payments |
|---|---|---|
| **Big** | Top 100 | 40% |
| **Medium** | Next 2,000 | 40% |
| **Small** | The other 17,900 | 20% |

To pick a merchant: first pick a tier by its share, then pick a merchant in that tier at random. The big tier is also what makes **hot keys** for V2 ([design doc §14.2](03-design-doc.md#142-hot-keys-fr-56-fr-57)).

---

## 5. Honest behaviour model

Each user gets a few fixed traits when the population is built. Then each simulated day, their payments follow those traits.

### 5.1 How often a user pays

**Most users pay 1–5 times a day.** Some pay more.

| Activity tier | Share of users | Payments per day |
|---|---|---|
| Light | 40% | 1 – 2 |
| Regular | 45% | 3 – 5 |
| Heavy | 15% | 6 – 15 |

Each day, a user's count is picked at random within their tier's range. On average that's about 4 payments per user per day, so 200,000 users make roughly 800,000 payments a day, about 10 per second on average. That's the **natural rate**.

### 5.2 When in the day

| Time of day | Share of the day's payments |
|---|---|
| 00:00 – 06:00 | 5% |
| 06:00 – 12:00 | 25% |
| 12:00 – 18:00 | 30% |
| 18:00 – 24:00 | 40% |

Within each period, times are picked at random.

### 5.3 How much

Each user has a **spending level**: low (30% of users, ranges × 0.5), medium (50%, × 1) or high (20%, × 2). Their personal range for a category is the category's typical range (§4.2) times that multiplier.

For each payment:

| Chance | Amount |
|---|---|
| 90% | Random within the user's normal range for that category |
| 9% | Between 1× and 3× the top of their range (a bigger-than-usual purchase) |
| 1% | Between 3× and 10× the top of their range (a rare big one-off) |

Amounts are whole rupees, stored as paise (`long`), never `double` ([ADR-011](adr/ADR-011-money-as-paise.md)).

### 5.4 Who they pay

Each user has a **favourites list**: 3–8 regular merchants and 2–6 friends or family (other users).

| Chance | Payee |
|---|---|
| 80% | Someone from their favourites |
| 15% | A merchant picked by popularity (§4.3), possibly one they've never paid |
| 5% | A new person (another user, never paid before) |

**Adding payees:** before paying a new *person*, the simulator sends an `ADD_PAYEE` request, a few seconds to a few minutes earlier. Merchants are paid directly with no `ADD_PAYEE` (like scanning a shop's QR code) (D-4).

### 5.5 Which device

Users with one device always use it. Users with more devices use their main one 90% of the time and another one 10% of the time.

---

## 6. Fraud scenarios

The four scenarios from the [PRD §8](01-product-requirements.md#8-fraud-scenarios-the-system-must-catch-simulated). Each run of a scenario is an **incident** with its own incident ID. Every request in an incident is labelled `FRAUD` with the scenario name, including any `ADD_PAYEE` requests.

The "rule kinds that should catch it" column describes *kinds* of rules. Exact syntax is in the [rule language spec](04-rule-language-spec.md); examples here are illustrative.

### 6.1 Account takeover (ATO)

**The story:** a fraudster gets into an honest user's account and drains it from their own phone.

**Steps:**
1. Pick a **victim**: a random honest user. Their history and profile are normal; that's the point.
2. The fraudster uses a **brand-new device** never seen before.
3. With 60% chance, add 1–2 new payees first (`ADD_PAYEE`), 1–5 minutes before paying. These payees are mule accounts.
4. Send a **burst of 3–8 payments** within 2–10 minutes, 15–90 seconds apart.
5. Amounts are **3–10× the victim's 30-day maximum** (from their profile), capped at ₹1,00,000 per payment.
6. Payees: 80% mule accounts (new to the victim), 20% a `SHOPPING` merchant (buying gift cards).

| Parameter | Default |
|---|---|
| Payments per burst | 3 – 8 |
| Burst length | 2 – 10 min |
| Amount | 3 – 10× victim's 30-day max, ≤ ₹1,00,000 |
| Payees added first | 0 – 2 (60% chance of any) |

**Rule kinds that should catch it:** new device for this user; amount far above the user's profile maximum; first payment to this payee (pair counter is 0, e.g. `pair_count(user, payee, 24h) == 0`); many payments from one device in a short time (e.g. `count(device, 1h)`); total sent in the last hour far above normal (`sum(user, 1h)`).

### 6.2 Money mule

**The story:** many people are tricked (for example by a fake job or investment offer) into sending money to one account. That account quickly passes the money on.

**Steps:**
1. Pick a mule account from the pool. Its profile shows a **young account** (1–14 days old) with little history.
2. Over 30–60 minutes, **20–60 different honest users** (the scam victims) pay it. Each victim first adds it as a payee (`ADD_PAYEE`), then pays once (10% pay twice). Victims use **their own usual devices**, which is why device rules miss this scenario.
3. Amounts ₹2,000 – ₹25,000 each.
4. Within the next hour, the mule sends **1–3 payments** to another mule account, together worth 80–95% of what it received (passing the money on).

| Parameter | Default |
|---|---|
| Different payers | 20 – 60 |
| Fan-in period | 30 – 60 min |
| Amount per payer | ₹2,000 – ₹25,000 |
| Cash-out payments | 1 – 3, 80–95% of total received |

**Rule kinds that should catch it:** many different payers to one payee in an hour (e.g. `distinct_payers(payee, 1h) > 20`), combined with a young payee account from the profile and a "not saturated" check; total received by the payee in an hour (`sum(payee, 1h)`).

### 6.3 Card testing

**The story:** a fraudster has a batch of stolen card or account details and makes many tiny payments to find out which ones work, then uses the working ones for a big payment.

**Steps:**
1. The actor is either a **new account** (0–3 days old, 70%) or a taken-over honest account (30%), always on **one new device**.
2. **20–100 tiny payments** of ₹1 – ₹10 over 5–15 minutes, 3–20 seconds apart, to 1–5 `SHOPPING` merchants.
3. With 50% chance, follow with 1–2 **large payments** of ₹5,000 – ₹50,000 within 30 minutes (cashing out).

| Parameter | Default |
|---|---|
| Tiny payments | 20 – 100 |
| Tiny amount | ₹1 – ₹10 |
| Testing period | 5 – 15 min |
| Cash-out | 50% chance, 1–2 payments of ₹5,000 – ₹50,000 |

**Rule kinds that should catch it:** many payments from one device or user in a minute or hour (`count(device, 1m)`, `count(user, 1h)`) while the total amount stays tiny (`sum(user, 1h)` low); a brand-new account. Counters count **attempts**, including blocked ones ([ADR-006](adr/ADR-006-attempt-counters.md)), so blocking the early tiny payments doesn't hide the later ones. In V2, many `FAILED` outcomes from the outcome feed add another strong signal.

### 6.4 Payee-add spree

**The story:** someone with access to an account adds many new payees in a short time, then sends large payments to them.

**Steps:**
1. Pick a victim. The fraudster uses a new device (60%) or the victim's own device (40%: a stolen unlocked phone or a hijacked session; harder to catch).
2. Send **5–15 `ADD_PAYEE` requests** within 10–30 minutes, 30–180 seconds apart. The payees are mule accounts.
3. Within the next hour, send **1–5 large payments** (₹10,000 – ₹1,00,000) to the newly added payees.

| Parameter | Default |
|---|---|
| Payees added | 5 – 15 |
| Adding period | 10 – 30 min |
| Large payments | 1 – 5, ₹10,000 – ₹1,00,000 |
| Same device as victim | 40% |

**Rule kinds that should catch it:** at the `ADD_PAYEE` checkpoint, many payees added by one user in an hour; at the `PAYMENT` checkpoint, a large first payment to a payee (pair counter 0) shortly after a burst of payee adds.

---

## 7. Tricky honest behaviours (false-positive makers)

Real honest users sometimes look exactly like fraud. Without them, every rule looks perfect, which teaches nothing. These behaviours are labelled `HONEST` with their own scenario name, so the report can show *which* honest behaviour each rule wrongly flags.

| Behaviour | What happens | Which rules it trips | Default |
|---|---|---|---|
| **`SALARY_DAY`** | On the salary day, 60% of users make one large transfer (rent or family support) of ₹8,000 – ₹40,000 to a usual payee, and everyone pays 1.5× more often that day. | Amount above the profile maximum (last month's rent may have fallen outside the 30-day profile window); higher velocity. | Off; `--salary-day <date>` |
| **`FESTIVAL`** | On a festival day, 30% of users make 2–4× their usual number of `SHOPPING` and `GROCERY` payments, with amounts 1.5–3× normal, often at merchants they've never paid. | Velocity rules; first-payment-to-payee rules; amount rules. | Off; `--festival-day <date>` |
| **`NEW_PHONE`** | Each day, 0.3% of users switch to a new device permanently. On the first day, normal payments come from a never-seen device. | New-device rules. A good rule combines "new device" with "unusual amount" so a normal-sized payment from a new phone isn't blocked. | On, 0.3% per day |
| **`SMALL_SHOP`** | 1% of individual (`P2P`) accounts are small shop owners taking payments in their personal account. In the evening peak they receive from 20–80 different customers an hour, ₹20 – ₹500 each. Their accounts are old (over a year). | Mule fan-in rules (`distinct_payers`). A good mule rule also checks account age or amount size. | On, 1% of individual payees |

---

## 8. Profile history (FR-50)

Prahari reads slow-changing facts from **profiles**, refreshed nightly from Postgres ([design doc §2](03-design-doc.md#2-the-big-picture)). The simulator must produce profiles that agree with the traffic it will send. Otherwise every honest user looks strange and the detection numbers are nonsense.

### 8.1 How profiles are produced

We don't simulate 30 days of full traffic. We generate each entity's **30-day summary** straight from the same behaviour model, using the same seed (D-5):

The fields are exactly the profile fields in the [rule language spec §7.2](04-rule-language-spec.md#72-profile-fields); the columns are in [06 Data and storage](06-data-and-storage.md).

| Profile field | How it's generated |
|---|---|
| User `exists` | A row is written for every user in the population, so this is `true`. |
| User `account_age_days` | Random 30 days – 8 years for honest users. Card-testing new accounts: 0–3 days. |
| User `txn_count_30d` | 30 × the user's daily rate, ±20%. |
| User `avg_amount_30d` and `max_amount_30d` | Draw `txn_count_30d` amounts with the **same amount picker** as live traffic (§5.3), keep only the average and the maximum. |
| Payee `exists` | A row for every payee and mule account in the population. |
| Payee `account_age_days` | Merchants and honest users: 30 days – 8 years. `SMALL_SHOP` owners: over 1 year. Mule accounts: 1–14 days. |
| Payee `distinct_payers_30d` | From the payee's popularity: big merchants get many, small ones few. Mules: almost none. |
| Payee `is_merchant` | `true` for merchants (§4.2), `false` for people and mules. |

Some facts are not profile fields. The simulator puts them in each request instead ([API spec §2](05-api-spec.md)): `device_is_new` is true the first time a user pays from a device (fraudster devices, and the new phone of a `NEW_PHONE` user); `payee_is_new` is true for a first payment or add to that payee; the merchant category comes from §4.2, or `P2P` for people.

Because the live amounts and the profile amounts come from the same picker, they agree naturally. A simulator test checks it: for users with at least 10 payments in a fast-forward run, at least 95% have a median live amount between 0.5× and 2× their profile's `avg_amount_30d` ([TS-16](08-test-plan.md#411-the-remaining-suites)).

**Profiles stay fixed for the whole run.** They describe the 30 days before the run starts. Detection runs are normally 1 simulated day (up to 7 allowed) (D-6).

### 8.2 How profiles get into Postgres

1. `prahari-sim profiles` writes two CSV files: `profiles/users.csv` and `profiles/payees.csv`.
2. With `--load-postgres`, it bulk-loads them using Postgres `COPY` (much faster than row-by-row inserts for 200,000+ rows) into the profile tables defined in [06 Data and storage](06-data-and-storage.md), as a new profile version.
3. It then calls Prahari's admin "reload profiles" endpoint ([API spec](05-api-spec.md)), so the server swaps in the new version (FR-22, FR-23). In fast-forward mode, the in-process engine loads them at start.

---

## 9. Traffic control

### 9.1 Settings

| Setting | Flag | Default | Meaning |
|---|---|---|---|
| Seed | `--seed` | required | Decides everything random (FR-51). |
| Mode | `--mode` | `realtime` | `realtime` or `fast-forward` (§3). |
| Target rate | `--rate` | `1000` | Requests per second. In fast-forward mode, per *simulated* second; the word `natural` means "whatever the behaviour model produces" (~10/s for 200,000 users). |
| Duration | `--duration` | `10m` | Real time in `realtime` mode, simulated time in `fast-forward` mode. |
| Users | `--users` | `200000` | Population size; other sizes scale from it (§4.1). |
| Scenario mix | `--mix` | see below | Share of all requests that belong to each fraud scenario. |
| Special days | `--salary-day`, `--festival-day` | off | §7. |
| Target | `--target` | `localhost:9090` | Prahari's gRPC address (`realtime` only). |
| Output folder | `--out` | `runs/<runId>` | Where files go (§10). |
| Labels folder | `--labels-dir` | `data/sim/` | Where the label file and run file go (§10). Must be the folder Prahari is configured to read labels from. |

The default rate of **1,000 req/s** is the realtime and benchmark rate. It is not the NFR-8 recovery reference: NFR-8 is a 24-hour journal of 5 million decisions, about 58 req/s on average (D-7).

Settings can also come from a YAML file (`--config sim.yaml`); flags override the file.

```yaml
seed: 42
mode: fast-forward
rate: natural
duration: 24h
users: 200000
mix:              # % of all requests
  ato: 0.5
  mule: 0.7
  card_testing: 0.5
  payee_spree: 0.3
salaryDay: 2027-04-01
newPhonePerDay: 0.3   # % of users
smallShopShare: 1.0   # % of individual payees
```

### 9.2 Scenario mix, explained

The default mix makes **2% of requests fraud**: ATO 0.5%, mule 0.7%, card testing 0.5%, payee-add spree 0.3%. Real fraud is usually far rarer. We use a high share so every run has enough fraud examples to count. "Honest requests affected %" doesn't depend on this share, but "share of flagged requests that are fraud" does, so we don't use that as a headline number.

Each scenario is a multi-step incident, so the simulator turns the percentage into "how often to start a new incident":

> **Example.** At 1,000 req/s, card testing at 0.5% means 5 card-testing requests per second. One card-testing incident has about 60 requests on average. So the simulator starts a new card-testing incident about every 12 seconds (60 ÷ 5).

### 9.3 Seeds and repeatability (FR-51)

- All randomness comes from one seed, split into **independent streams** (one each for the population, honest traffic, and each fraud scenario) using Java's `SplittableRandom`. So changing the fraud mix doesn't reshuffle the honest population, which makes "before vs after" comparisons fair.
- No decision in the simulator depends on wall-clock time, thread timing or hash-map iteration order.
- **Same seed and same settings → byte-identical request stream and label file.** A test checks this by running twice and comparing file checksums.

### 9.4 The open-model sender

The sender delivers planned requests to Prahari **on schedule, never waiting for answers**. This avoids coordinated omission, explained in the [benchmark plan §1.1](09-benchmark-plan.md#11-no-coordinated-omission).

1. The traffic generator produces planned requests in time order, each with an **intended send time**.
2. `realtime` mode: a scheduler thread sends each request at its intended time using a non-blocking gRPC call. Answers are handled when they arrive.
3. Latency = answer time − **intended** send time, recorded in an HdrHistogram and saved as `latency.hlog`.
4. Sender lag (actual − intended send time) is recorded too. If it's too high, the run is marked invalid ([benchmark plan, D-2](09-benchmark-plan.md#decisions-made-in-this-document)).
5. `fast-forward` mode: no scheduler. For each planned request, set the engine's clock to its planned time, send it, take the answer, move on.

The sender lives in `prahari-sim` (package `loadgen`), and `prahari-bench`'s load harness depends on it, so benchmarks and simulations measure the same way (D-8).

---

## 10. Output files

The label file and the run file go into the labels folder, named by start time and seed so each name is unique ([06 Data and storage §7](06-data-and-storage.md#7-simulator-label-files-fr-49)):

```
data/sim/
├── run-2027-04-01T10-15-00Z-s42.json      ← exact config, seed, commit, counts
└── labels-2027-04-01T10-15-00Z-s42.csv    ← the truth, one row per request
```

Everything else goes into the run's own folder:

```
runs/2027-04-01T10-15-00_seed42/
├── latency.hlog         ← realtime mode only
├── responses.csv        ← optional (--record-responses)
├── profiles/
│   ├── users.csv
│   └── payees.csv
└── journal/             ← fast-forward mode only (the in-process engine's journal)
```

### 10.1 Label file

CSV, so it opens in any spreadsheet. One row per request sent. The format is owned by [06 Data and storage §7](06-data-and-storage.md#7-simulator-label-files-fr-49); in short:

| Column | Meaning |
|---|---|
| `request_id` | Join key with the journal and back-test results. |
| `label` | `FRAUD` or `HONEST`. |
| `scenario` | `HONEST` (ordinary), `SALARY_DAY`, `FESTIVAL`, `NEW_PHONE`, `SMALL_SHOP` (tricky honest) or `ACCOUNT_TAKEOVER`, `MONEY_MULE`, `CARD_TESTING`, `PAYEE_ADD_SPREE` (fraud). |
| `actor_id` | The incident ID: groups the requests of one fraud incident. Empty for honest requests. |
| `step` | Position inside the incident (1 = first). Empty for honest. |

```csv
request_id,label,scenario,actor_id,step
7f3a9c0e5b2d4e18a6c1f09b3d7e2a45,HONEST,HONEST,,
c41e08d29a7b4f63b5e2d1a08c9f6e37,FRAUD,ACCOUNT_TAKEOVER,ato-0193,1
1b9d5f7a3c0e4d82a1f6e9c4b7d2a038,HONEST,SMALL_SHOP,,
```

The checkpoint and send time are not repeated here: the journal already has them, joined on `request_id`.

### 10.2 Run file

```json
{
  "runId": "2027-04-01T10-15-00_seed42",
  "simulatorCommit": "a1b2c3d",
  "workingTreeDirty": false,
  "seed": 42,
  "mode": "fast-forward",
  "config": { "rate": "natural", "duration": "24h", "users": 200000,
              "mix": { "ato": 0.5, "mule": 0.7, "card_testing": 0.5, "payee_spree": 0.3 } },
  "simulatedStart": "2027-03-31T10:15:00Z",
  "simulatedEnd":   "2027-04-01T10:15:00Z",
  "ruleSetVersionAtStart": 12,
  "profileVersion": 3,
  "counts": { "requests": 812345, "honest": 796098, "fraud": 16247,
              "byScenario": { "HONEST": 790011, "NEW_PHONE": 2410, "SMALL_SHOP": 3677,
                              "ACCOUNT_TAKEOVER": 4061, "MONEY_MULE": 5688, "CARD_TESTING": 4070, "PAYEE_ADD_SPREE": 2428 } }
}
```

Anyone with the run file and the same commit can re-create the run exactly.

---

## 11. Measuring detection (FR-42)

This is how we answer "which rules catch which fraud, and how many honest users do they bother?". It uses only counting and percentages.

### 11.1 The steps

1. **Run** the simulator in `fast-forward` mode at the natural rate for 1 simulated day. This gives a journal and a label file.
2. **Back-test** the rules you want to judge (current rules, or new candidates) over the run's time range, through the admin API, passing the run's label file ([design doc §8](03-design-doc.md#8-exact-replay-the-per-shard-sequence-trick) explains how back-tests replay the journal).
3. The back-test finds, for each rule, **which requests it matched**.
4. It **joins** those matches with the label file on `request_id`.
5. It **counts**, per rule, and prints the report.

### 11.2 What gets counted

| Number | How it's counted |
|---|---|
| **Frauds caught** | Fraud-labelled requests the rule matched. |
| **Frauds caught %** | Frauds caught ÷ all fraud requests. Also given per fraud scenario: e.g. "mule requests caught ÷ all mule requests". |
| **Honest requests affected** | Honest-labelled requests the rule matched, when the rule's action is not `ALLOW`. |
| **Honest affected %** | Honest requests affected ÷ all honest requests. Also broken down by honest scenario, to show *what kind* of honest user was hit. |
| **Incidents caught** | Fraud incidents where the rule matched at least one request. |

### 11.3 A worked example

Suppose a run has **1,000,000 requests**: **980,000 honest** and **20,000 fraud** (ATO 5,000, mule 7,000, card testing 5,000, payee-add spree 3,000). These numbers are made up to show the arithmetic.

| Rule | Fraud requests matched | …of its target scenario | Frauds caught % (all fraud) | Target scenario caught % | Honest requests affected | Honest affected % | Most honest hits from |
|---|---|---|---|---|---|---|---|
| `R_MULE_FANIN` | 3,400 | 3,200 mule | 3,400 ÷ 20,000 = **17.0%** | 3,200 ÷ 7,000 = **45.7%** | 1,470 | 1,470 ÷ 980,000 = **0.15%** | `SMALL_SHOP` (1,300) |
| `R_CARD_VELOCITY` | 4,300 | 4,100 card testing | **21.5%** | 4,100 ÷ 5,000 = **82.0%** | 490 | **0.05%** | `FESTIVAL` (400) |
| `R_ATO_NEWDEVICE_BIGAMOUNT` | 4,000 | 3,600 ATO | **20.0%** | 3,600 ÷ 5,000 = **72.0%** | 2,940 | **0.30%** | `NEW_PHONE` (1,900), `SALARY_DAY` (800) |
| `R_PAYEE_SPREE` | 2,500 | 2,300 payee spree | **12.5%** | 2,300 ÷ 3,000 = **76.7%** | 98 | **0.01%** | `HONEST` |
| **All rules together** | 12,900 | — | 12,900 ÷ 20,000 = **64.5%** | — | 4,900 | **0.50%** | |

**Note on the last row:** "all rules together" counts each request **once**, even if several rules matched it. It's not the sum of the rows above. The rows add up to 14,200 fraud matches, but 1,300 requests were matched by two rules, so the real total is 12,900.

**How an analyst reads this:**
- `R_MULE_FANIN` catches under half of mule *requests*. That's expected: it only fires after the 20th different payer, so the first 20 payments of every incident get through.
- But look at incidents: if there were 175 mule incidents (about 40 requests each) and the rule matched at least one request in 160 of them, it caught **160 ÷ 175 = 91% of incidents**, just late. Both numbers matter: "requests caught" is about money saved, "incidents caught" is about noticing the attack at all.
- Most of its honest hits are small shops. Next step: add "payee account younger than 30 days" to the rule, back-test again on the same run, and compare. Because the run and the back-test are both repeatable, the comparison is fair.

### 11.4 What these numbers do and don't mean

They show that each rule catches the patterns the simulator was written to produce, and which honest behaviours it trips over. They don't say anything about real-world fraud. The docs and the resume must say "on simulated traffic" every time ([benchmark plan §8](09-benchmark-plan.md#8-turning-results-into-resume-bullets-honestly)).

---

## 12. CLI usage

Build the command-line tool once:

```bash
./gradlew :prahari-sim:installDist
# The launcher (with a .bat version for Windows) is in:
#   prahari-sim/build/install/prahari-sim/bin/prahari-sim
```

The admin API key is read from the `PRAHARI_API_KEY` environment variable, never from a flag or a file in the repo (NFR-11).

**1. Generate profiles and load them into Postgres:**

```bash
prahari-sim profiles --seed 42 --users 200000 \
  --out runs/profiles-seed42 \
  --load-postgres jdbc:postgresql://localhost:5432/prahari \
  --admin http://localhost:8080
```

**2. A detection run (one simulated day, realistic behaviour):**

```bash
prahari-sim run --mode fast-forward --seed 42 --rate natural --duration 24h \
  --salary-day 2027-04-01
```

**3. A load run against a running server (used by benchmarks and end-to-end tests):**

```bash
prahari-sim run --mode realtime --seed 42 --rate 5000 --duration 10m \
  --target localhost:9090
```

**4. Back-test candidate rules on a run and print the detection report:**

```bash
prahari-sim backtest --run runs/2027-04-01T10-15-00_seed42 \
  --rules rules/candidates/ \
  --admin http://localhost:8080
```

This starts a back-test job through the admin API with the run's time range, the candidate rules and the plain name of the run's label file (Prahari reads it from its configured labels folder), waits for it, and prints the §11 report.

**5. Build a journal for the recovery-time test (NFR-8: 24 hours, about 5 million decisions):**

```bash
prahari-sim run --mode fast-forward --seed 7 --rate 58 --duration 24h \
  --out runs/recovery-24h
```

**6. Check that a seed is repeatable:**

```bash
prahari-sim run --mode fast-forward --seed 42 --duration 1h --out /tmp/a --labels-dir /tmp/a
prahari-sim run --mode fast-forward --seed 42 --duration 1h --out /tmp/b --labels-dir /tmp/b
sha256sum /tmp/a/labels-*.csv /tmp/b/labels-*.csv   # must be identical
```

---

## 13. How the simulator itself is tested

Covered by suite TS-16 in the [test plan](08-test-plan.md#411-the-remaining-suites):

| Check | Requirement |
|---|---|
| Same seed and settings → byte-identical requests and labels. | FR-51 |
| Each scenario's share of requests is within ±10% (relative) of the configured mix over a 1-hour run. | FR-48 |
| Every user and payee that appears in traffic has a profile; live amounts agree with profile amounts (§8.1). | FR-50 |
| The request object handed to the sender has no label; no label value, scenario name or incident ID appears in the journal. | FR-49 |
| Fraud device IDs, mule IDs and request IDs have the same format as honest ones. | FR-49 |

---

## Decisions made in this document

| ID | Decision | Why |
|---|---|---|
| D-1 | Labels never enter the live engine, the journal or rule evaluation. The only place Prahari reads them is the back-test report step, from a label file named in the back-test request: a plain file name in Prahari's configured labels folder ([API spec](05-api-spec.md) B1, `labelsFile`). | FR-42 asks the back-test to report frauds caught "if labels are available"; FR-49 says labels are never sent to Prahari. This reading satisfies both: labels never touch the decision path. |
| D-2 | Two run modes: `realtime` (gRPC, wall clock, target rate) and `fast-forward` (in-process engine, simulated clock). Detection is measured in `fast-forward` mode at the natural rate. | Realistic users produce only ~10 req/s for 200,000 users, far below benchmark rates. The design doc's injectable clock makes fast-forward possible without changing the API. |
| D-3 | A fast-forward run's simulated time starts at "now minus the simulated duration" by default. | The journal then ends near the present, so a normal server can open it for back-tests. |
| D-4 | `ADD_PAYEE` is sent only before the first payment to a new *person*. Merchants are paid directly. | Matches how scan-and-pay works and keeps the add-payee checkpoint meaningful. |
| D-5 | Profiles are generated as 30-day summaries straight from the behaviour model (drawing amounts with the same picker), not by simulating 30 full days of traffic. | Much faster, and consistent with live traffic by construction. A test checks the consistency. |
| D-6 | Profiles stay fixed for a whole run. Detection runs are 1 simulated day by default, at most 7. | Avoids simulating the nightly refresh. Over a few days the profiles stay realistic enough. |
| D-7 | The simulator's default rate is 1,000 req/s, the realtime and benchmark rate. The NFR-8 recovery journal is built separately at about 58 req/s for 24 hours (5 million decisions). | 1,000 req/s matches the end-to-end test rate. A full day at 1,000 req/s (about 86 million records) is a benchmark load, not the recovery reference (NFR-8); disk use per rate is in [06 Data and storage](06-data-and-storage.md) §3.6. |
| D-8 | The open-model sender lives in `prahari-sim` (package `loadgen`), and `prahari-bench` depends on `prahari-sim`. | One sender for simulations and benchmarks, without adding a new module to the design doc's layout. |
| D-9 | Default fraud mix is 2% of requests (ATO 0.5%, mule 0.7%, card testing 0.5%, payee spree 0.3%). Default tricky honest settings: `NEW_PHONE` 0.3% of users per day, `SMALL_SHOP` 1% of individual payees; salary and festival days off unless set. | Enough fraud to count reliably; honest noise always present. |
| D-10 | Population numbers (activity tiers, categories, amount ranges, merchant tiers) are plain starting guesses, not real-world data. | No real data is available or allowed (PRD non-goals). Simple tiers keep the maths easy to explain. |
