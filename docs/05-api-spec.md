# 05 · API spec

> **What is this document?**
> The exact contract for everything that goes in and out of Prahari: the **decision API** that payment services call (gRPC), and the **admin API** that analysts and engineers use (REST). For every call it lists the request, the response, the errors and the requirements it covers.
> Often called an **API spec** or **interface spec**. For gRPC services, teams often keep the `.proto` file itself as the spec, with comments. REST APIs are often described in **OpenAPI** (a standard machine-readable format). This document is the human-readable version. The `.proto` file in `proto/` and the code must match it.

| | |
|---|---|
| **Status** | Draft v1 |
| **Owner** | Aira Jena |
| **Last updated** | 2026-12-24 |
| **Requirements** | FR-1 to FR-13, FR-22 to FR-24, FR-31 to FR-37, FR-42, FR-43, FR-46, FR-47, FR-52 to FR-56, FR-58, FR-59 in the [requirements spec](02-requirements-spec.md) |
| **Related** | [03 Design doc](03-design-doc.md), [04 Rule language spec](04-rule-language-spec.md), [12 Security and privacy](12-security-and-privacy.md) |

New words are explained the first time they appear. Everything else is in the [glossary](glossary.md).

---

## 1. Two doors

Prahari is one process with two doors (design doc §2). It can also read what became of the payments from Kafka (§4):

| | Decision API | Admin API |
|---|---|---|
| **Who calls it** | Payment services (the simulator; later Hisaab) | Fraud analysts, on-call engineers, scripts |
| **Protocol** | gRPC (binary messages over HTTP/2, defined in a `.proto` file) | REST (HTTP + JSON) |
| **Port** | `9090` | `8080` |
| **Built with** | grpc-java, no Spring on this path ([ADR-008](adr/ADR-008-grpc-for-decisions.md)) | Spring Boot |
| **Speed** | Milliseconds, thousands per second | Human speed |
| **Auth (V1)** | None: listens on a private network only (§2.9) | API key in `X-Api-Key` header (FR-47) |
| **Version in** | Protobuf package `prahari.v1` | URL prefix `/api/v1` |

Why two different styles? The decision API is on the payment's critical path, so it uses the fastest standard option. The admin API is used rarely, by people and scripts, so it uses the most familiar option. Keeping Spring off the decision path also keeps the hot path small and easy to measure.

---

## 2. Decision API (gRPC)

### 2.1 The `.proto` file

This file lives at `proto/prahari/v1/decision.proto`. Comments are part of the contract.

```proto
syntax = "proto3";

package prahari.v1;

import "google/protobuf/timestamp.proto";

option java_multiple_files = true;
option java_package = "prahari.grpc.v1";
option java_outer_classname = "DecisionProto";

// The decision door. One call: "should this action go ahead?"
service DecisionService {
  // Returns a decision within the server time limit (default 20 ms), every time.
  // Overload and timeouts are answered with a fallback decision and status OK,
  // never with an error status. See section 2.4 of the API spec.
  rpc Decide(DecideRequest) returns (DecideResponse);
}

// The moment at which Prahari is asked. Called "checkpoints".
enum Checkpoint {
  CHECKPOINT_UNSPECIFIED = 0;  // Never valid. Rejected with INVALID_ARGUMENT.
  CHECKPOINT_PAYMENT     = 1;  // The user is about to send money.
  CHECKPOINT_ADD_PAYEE   = 2;  // The user is about to add a new payee.
}

enum Action {
  ACTION_UNSPECIFIED = 0;  // Never sent by Prahari.
  ACTION_ALLOW       = 1;  // Let it go through.
  ACTION_CHALLENGE   = 2;  // Ask the user to prove it's them (for example an OTP).
  ACTION_REVIEW      = 3;  // Hold it for a human analyst.
  ACTION_BLOCK       = 4;  // Stop it.
}

enum FallbackReason {
  FALLBACK_REASON_UNSPECIFIED = 0;  // Not a fallback: rules decided normally.
  FALLBACK_REASON_TIMEOUT     = 1;  // Facts weren't gathered within the time limit (FR-7).
  FALLBACK_REASON_OVERLOAD    = 2;  // A shard queue or the journal queue was full; answered at once (FR-9).
}

message DecideRequest {
  // Caller-chosen ID for this request. Reusing it within 10 minutes returns the
  // same decision and changes no counters (FR-11). 1-64 chars: A-Z a-z 0-9 . _ : -
  string request_id = 1;

  Checkpoint checkpoint = 2;

  // Who is paying, from which device, to whom. 1-64 chars each, same characters as request_id.
  // At CHECKPOINT_ADD_PAYEE, payee_id is the payee being added.
  string user_id   = 3;
  string device_id = 4;
  string payee_id  = 5;

  // Amount in paise (1 rupee = 100 paise). Never a float.
  // CHECKPOINT_PAYMENT: 1 to 1,000,000,000,000. CHECKPOINT_ADD_PAYEE: must be 0.
  int64 amount_paise = 6;

  // Optional. For example "P2P". Up to 32 chars: A-Z a-z 0-9 _. Must be empty at ADD_PAYEE.
  string merchant_category = 7;

  // The caller's knowledge. A device is new for 24 hours after this user first used it.
  // A payee is new until this user has paid them once; adding them doesn't count.
  bool device_is_new = 8;
  bool payee_is_new  = 9;

  // Optional. When the caller created the request. Recorded for debugging only.
  // Counters ALWAYS use Prahari's own receive time (design doc section 3, step 3).
  google.protobuf.Timestamp client_time = 10;

  // Optional free-form tags, for example {"app_version": "4.2.0"}.
  // Up to 16 entries; key 1-64 chars, value up to 256 chars.
  // Written to the journal. NOT visible to rules.
  map<string, string> metadata = 11;
}

message DecideResponse {
  // Unique ID for this decision. Opaque: don't parse it (section 2.8 of the API spec).
  string decision_id = 1;

  Action action = 2;

  // Why. IDs of all live rules that matched, strictest action first (FR-2),
  // or one of FALLBACK_TIMEOUT / FALLBACK_OVERLOAD. Empty when ALLOW with no matches.
  // Open-ended: new codes appear whenever analysts add rules.
  // For the payment service and analysts only: never show them to end users.
  repeated string reason_codes = 3;

  int64 rule_set_version = 4;   // The one rule set used for this decision (FR-4, FR-5).
  int64 profile_version  = 5;   // The one profile load used (FR-24).

  bool fallback = 6;                    // True if this is a fallback decision.
  FallbackReason fallback_reason = 7;   // Why, when fallback is true.

  // Time inside Prahari for THIS call, from receive to reply, in microseconds.
  // Excludes the network. For an idempotent replay, it's the time of the cache lookup.
  int64 server_latency_micros = 8;

  // True if this answer came from the idempotency cache: the same request_id
  // was already decided, so nothing was evaluated or counted this time.
  bool idempotent_replay = 9;
}
```

### 2.2 Field rules for `DecideRequest`

Prahari checks these before touching the idempotency cache or any counter. A request that fails any check gets `INVALID_ARGUMENT` (§2.4), is **not** counted, **not** cached and **not** journaled.

| Field | Required | Rule |
|---|---|---|
| `request_id` | Yes | 1–64 characters from `A-Z a-z 0-9 . _ : -`. |
| `checkpoint` | Yes | `CHECKPOINT_PAYMENT` or `CHECKPOINT_ADD_PAYEE`. |
| `user_id`, `device_id`, `payee_id` | Yes | 1–64 characters from the same set. |
| `amount_paise` | `PAYMENT`: yes | `PAYMENT`: 1 to 1,000,000,000,000 (₹1,000 crore). `ADD_PAYEE`: must be 0. |
| `merchant_category` | No | Up to 32 characters from `A-Z a-z 0-9 _`. Must be empty at `ADD_PAYEE`. |
| `device_is_new`, `payee_is_new` | No | Default `false`. Prahari trusts the caller here: the caller knows the user's device and payee history. |
| `client_time` | No | Not checked against Prahari's clock. Never used for counters. |
| `metadata` | No | Max 16 entries. Key 1–64 characters. Value max 256 characters. |

The whole request must be under 64 KB (the server's maximum message size).

How request fields appear to rules: `amount_paise` → `txn.amount`, `merchant_category` → `txn.merchant_category`, `device_is_new` → `device.is_new`, `payee_is_new` → `payee.is_new` ([04 Rule language spec §7.1](04-rule-language-spec.md#71-request-fields)). The proto names checkpoints `CHECKPOINT_PAYMENT` and `CHECKPOINT_ADD_PAYEE` (protobuf style); everywhere else they're just `PAYMENT` and `ADD_PAYEE`.

### 2.3 Examples

These are shown in protobuf's standard JSON form for readability. (In that form, `int64` values are written as strings.) On the wire they are binary.

**A normal decision.** Request:

```json
{
  "requestId": "pay-20261224-000123",
  "checkpoint": "CHECKPOINT_PAYMENT",
  "userId": "U123",
  "deviceId": "D77",
  "payeeId": "P9",
  "amountPaise": "1500000",
  "merchantCategory": "P2P",
  "deviceIsNew": true,
  "payeeIsNew": true,
  "clientTime": "2026-12-24T10:15:30.120Z",
  "metadata": { "app_version": "4.2.0" }
}
```

Response (₹15,000 from a new device, two live rules matched):

```json
{
  "decisionId": "d-1766570400000123",
  "action": "ACTION_REVIEW",
  "reasonCodes": ["ATO_FAR_ABOVE_NORMAL", "ATO_NEW_DEVICE_BIG_AMOUNT"],
  "ruleSetVersion": "12",
  "profileVersion": "5",
  "fallback": false,
  "fallbackReason": "FALLBACK_REASON_UNSPECIFIED",
  "serverLatencyMicros": "412",
  "idempotentReplay": false
}
```

**A fallback decision** (the shards didn't answer within 20 ms; amount over the ₹2,000 threshold, so `REVIEW`, FR-8):

```json
{
  "decisionId": "d-1766570400000124",
  "action": "ACTION_REVIEW",
  "reasonCodes": ["FALLBACK_TIMEOUT"],
  "ruleSetVersion": "12",
  "profileVersion": "5",
  "fallback": true,
  "fallbackReason": "FALLBACK_REASON_TIMEOUT",
  "serverLatencyMicros": "20140",
  "idempotentReplay": false
}
```

**A retry of the first request** (same `requestId`, same fields). Same decision, nothing counted:

```json
{
  "decisionId": "d-1766570400000123",
  "action": "ACTION_REVIEW",
  "reasonCodes": ["ATO_FAR_ABOVE_NORMAL", "ATO_NEW_DEVICE_BIG_AMOUNT"],
  "ruleSetVersion": "12",
  "profileVersion": "5",
  "fallback": false,
  "fallbackReason": "FALLBACK_REASON_UNSPECIFIED",
  "serverLatencyMicros": "9",
  "idempotentReplay": true
}
```

### 2.4 Status codes

Every gRPC call ends with a **status code**. `OK` means "here is a response". Anything else means "no response; here is why". This table is the complete list Prahari uses.

| Status | When | Should the caller retry? |
|---|---|---|
| `OK` | Every decision, **including fallback decisions** for timeout and overload. | No. A fallback is a real answer. |
| `INVALID_ARGUMENT` | A field breaks a rule in §2.2. The message names the field, for example `amount_paise: must be 0 for CHECKPOINT_ADD_PAYEE`. | No. Fix the request. |
| `ALREADY_EXISTS` | The `request_id` was used in the last 10 minutes with a **different payload** (§2.5). Message: `request_id 'pay-20261224-000123' was already used in the last 10 minutes with different request fields`. | No. This is a caller bug: one ID, one request. |
| `UNAVAILABLE` | Prahari isn't accepting calls: still recovering at startup (the port isn't open yet, so the client library reports this), or shutting down. | Yes (§2.7). |
| `DEADLINE_EXCEEDED` | Prahari never sends this itself. The caller's **own** gRPC library reports it when the caller's deadline runs out first, for example because of a slow network. See §2.6. | Yes, with the same `request_id`. |
| `CANCELLED` | The caller cancelled the call. Prahari still finishes the decision (§2.6). | Caller's choice. |
| `INTERNAL` | A bug in Prahari. Logged with the `request_id`. | No. Use the caller fallback (§2.7). |

**Not used: `RESOURCE_EXHAUSTED`.** gRPC has a status for "too busy". Prahari doesn't use it for overload. When a shard queue or the journal queue is full, it answers `OK` with a fallback decision and `FALLBACK_OVERLOAD` instead (FR-9, design doc §11). The reason: a payment service needs *an answer* in milliseconds, not an error to handle. (The gRPC library itself may still send `RESOURCE_EXHAUSTED` for a message over the 64 KB size limit. That is a malformed request, not overload.)

**Not used in V1: `UNAUTHENTICATED`.** See §2.9.

Prahari also exposes the standard gRPC health service (`grpc.health.v1.Health`) on port 9090. It reports `SERVING` once recovery has finished and `NOT_SERVING` while shutting down.

### 2.5 Idempotency (FR-11, FR-12, FR-13)

**Idempotency** means "doing the same request twice has the same effect as doing it once". Callers retry when they time out, so the same request can arrive twice. Without idempotency, a retry would add the payment to the counters twice and make honest users look suspicious.

The rules:

1. **Key.** The `request_id` alone is the key. It is remembered for **10 minutes** after it was first received. After that, the same ID is treated as a new request.
2. **Same payload → same answer (FR-11).** "Same payload" means these fields are all equal: `checkpoint`, `user_id`, `device_id`, `payee_id`, `amount_paise`, `merchant_category`, `device_is_new`, `payee_is_new`. The repeat gets the stored response, with the same `decision_id`, `action`, `reason_codes`, versions and fallback fields. Only `server_latency_micros` changes, and `idempotent_replay` is `true`. No counter changes.
3. **Different payload → error.** If any of those fields differ, the answer is `ALREADY_EXISTS` and nothing is counted. (This is the standard rule for idempotency keys in payment APIs.) `client_time` and `metadata` are **not** compared: a retry may legitimately carry a new client time.
4. **At the same time (FR-12).** If two calls with the same ID arrive together, the first one starts the evaluation and the second waits for it. Both get the same decision. Counters change once. (Design doc §12: both share one in-progress `CompletableFuture`.)
5. **Fallbacks are remembered too.** If the first attempt got a fallback, a retry gets the same fallback, even if Prahari could decide now. Same ID, same answer.
6. **Invalid requests are not remembered.** A request rejected with `INVALID_ARGUMENT` leaves no trace, so the caller can fix it and resend with the same ID.
7. **Repeats are not journaled again.** The journal holds the original decision. Repeats are counted in a metric.
8. **After a restart (FR-13).** Recovery rebuilds the cache from the last 10 minutes of the journal before the port opens. **Known limit:** decisions in the last group-commit interval before a crash (up to about 5 ms, NFR-5) may be missing from the journal. A retry of one of those is treated as new and counted. This is the same tradeoff the design doc accepts for counters ([ADR-005](adr/ADR-005-journal-group-commit.md)).

### 2.6 Deadlines

There are two clocks. Keep them apart:

| | Server time limit | Client deadline |
|---|---|---|
| **Who sets it** | The rule set's configuration (default 20 ms, FR-7, FR-10) | The caller, on each gRPC call |
| **Starts** | When Prahari receives the request | When the caller sends it |
| **When it runs out** | Prahari answers with the fallback (`OK`, `FALLBACK_TIMEOUT`) | The caller's library gives up and reports `DEADLINE_EXCEEDED` |

Prahari makes its decision using **only the server time limit**. It doesn't shorten its work to fit the client's deadline. If the client deadline runs out first:

- the caller sees `DEADLINE_EXCEEDED`;
- Prahari still finishes the decision, updates counters (the attempt happened, FR-18), journals it and caches it;
- the caller's retry with the same `request_id` gets that cached decision (or waits for it, if it's still in progress).

The same applies to `CANCELLED`. One exception: if the caller gives up before Prahari has *started* on the call, the call is dropped, because gRPC doesn't hand it over any more. Then nothing was counted or journaled, and a retry is simply the first attempt. Either way this keeps counters honest: a request is counted exactly once whether or not the caller waited for the answer.

### 2.7 Client guidance

For anyone writing a caller (the simulator, Hisaab):

1. **Keep a few gRPC channels open and spread the calls over them.** Opening a connection per call is slow. A single connection is not enough either: gRPC serves each connection with one network thread at both ends, and at 5,000 calls per second that thread was busy 62% of the time. After a pause of 0.3 s it needed 0.8 s to catch up, and now and then it never did. The simulator uses 4 ([09](09-benchmark-plan.md) §7.3). Many small callers with one connection each are fine.
2. **Set a deadline on every call: the server time limit plus a network allowance.** Recommended: **50 ms** with the default 20 ms limit. A deadline shorter than the server time limit throws away answers Prahari was about to give.
3. **Generate one `request_id` per real action**, for example from the payment's own ID. Reuse it on every retry of that action, and never for anything else.
4. **Retry only on `UNAVAILABLE` and `DEADLINE_EXCEEDED`.** Send the **identical** request (same ID, same fields). At most **2 retries** (3 attempts in total). Wait about 5 ms, then 10 ms, adding random jitter (±50%) so many callers don't retry in lockstep. Stay within the payment's overall time budget, and inside the 10-minute idempotency window.
5. **Never retry** `OK` (including fallbacks), `INVALID_ARGUMENT` or `ALREADY_EXISTS`.
   **Stop retrying while most calls fail.** A retry helps against one lost call. When Prahari is overloaded, retries triple its load and keep it from recovering. The simulator has a budget of 100: a failed attempt costs 1, an answer gives back 0.1, and it only retries while more than half is left.
6. **If every attempt fails, apply the same fallback rule yourself:** `ALLOW` if the amount is ≤ ₹2,000, otherwise `REVIEW`; `ALLOW` for `ADD_PAYEE` (FR-8). Log it with reason `CLIENT_FALLBACK`. A payment must never hang because the risk engine is down.
   **Reconnect quickly.** After a failed connection, gRPC waits longer and longer before it tries again, up to minutes. The simulator resets that wait (`resetConnectBackoff`), at most once a second.
7. **Treat an unknown `Action` value as `ACTION_REVIEW`** (§6.1), and never hard-code the list of reason codes.
8. **Never show reason codes to end users.** Rule IDs are descriptive on purpose (for example `MULE_MANY_PAYERS`), so showing them would tell a fraudster which rule fired ([12 Security and privacy](12-security-and-privacy.md), T-4). Show a generic message instead; reason codes are for the payment service, support staff and analysts.

The retry policy can be set in the client's gRPC channel configuration or written by hand. Either way, the simulator uses exactly these values so benchmark numbers are comparable.

### 2.8 What `decision_id` looks like

`decision_id` is an opaque string. Callers store it and show it to support staff; they must not parse it. In V1 it is the **global sequence number** written as text, for example `d-1766570400000123` (design doc §4, Sequencer; [06 Data and storage](06-data-and-storage.md) §3.5). On each boot the sequence starts at max(last journal sequence + 1, current time in microseconds). The time part matters: after a crash, up to ~5 ms of decisions may be missing from the journal (NFR-5), so "last journal sequence + 1" alone could hand out a number again. Starting at least at the current time in microseconds jumps past any number used before the crash, so decision IDs never repeat.

### 2.9 Security of the decision API (V1)

In V1, the decision API has **no authentication**. It is meant to listen only on `localhost` or a private network, next to its caller. This keeps the hot path simple and measurable. The risks and the plan for adding authentication (for example mutual TLS) belong in [12 Security and privacy](12-security-and-privacy.md). The admin API, which can change rules, always requires an API key.

---

## 3. Admin API (REST)

### 3.1 Conventions

These apply to every endpoint below.

| Topic | Convention |
|---|---|
| **Base URL** | `http://<host>:8080/api/v1` |
| **Auth** | Header `X-Api-Key: <key>` on every request except `GET /health`. Missing or wrong key → `401 UNAUTHORIZED` (FR-47). Keys are configured outside the repository as `name:SHA-256-hash` pairs, read at startup from an environment variable or an external config file (NFR-11). There is no key table in Postgres. The key's **name** is recorded as `createdBy` / `publishedBy`, so every change has an author. Key handling is detailed in [12 Security and privacy](12-security-and-privacy.md). |
| **Format** | JSON, UTF-8. Field names in `camelCase`. Clients must ignore fields they don't recognise (§6.2). |
| **Times** | ISO-8601 in UTC, for example `2026-12-24T10:15:00Z`. |
| **Unknown fields** | A request with a field the server doesn't know is refused with `400`. A misspelt `timeLimitMs` must not be ignored silently. |
| **Money** | Whole paise in fields ending `Paise`, for example `"fallbackThresholdPaise": 200000`. Rule *conditions* are written in rupees ([04 §5.2](04-rule-language-spec.md#52-money-rupees-in-paise-inside)). |
| **Durations** | Milliseconds in fields ending `Ms`. |
| **Startup** | The admin port opens during recovery so `/health` can report progress. Until recovery finishes, every other endpoint returns `503 NOT_READY`. |

### 3.2 Pagination

List endpoints return one **page** at a time, newest first.

- Request: `?limit=50&cursor=<value>`. `limit` is 1–200, default 50. Leave out `cursor` for the first page.
- Response: `{ "items": [ ... ], "nextCursor": "eyJ2IjoxMX0" }`. Pass `nextCursor` back to get the next page. `nextCursor` is `null` on the last page.
- The cursor is **opaque**: a token the server understands and the client doesn't. A broken cursor returns `400 VALIDATION_FAILED`.

Cursors are used instead of page numbers (`?page=3`) because they don't skip or repeat items when new ones are added between requests.

### 3.3 Error shape

Every error, from every endpoint, has the same JSON shape:

```json
{
  "error": {
    "code": "RULE_COMPILE_FAILED",
    "message": "The rule has 1 error.",
    "details": [
      {
        "ruleId": "ATO_NEW_DEVICE_BIG_AMOUNT",
        "field": "condition",
        "line": 1,
        "column": 1,
        "message": "unknown field 'txn.amout'. Did you mean 'txn.amount'?"
      }
    ],
    "traceId": "4be1f0a29c7d3e15"
  }
}
```

| Field | Meaning |
|---|---|
| `code` | Stable, machine-readable. Clients branch on this, never on `message`. |
| `message` | Human-readable summary. May change wording. |
| `details` | Optional list of specific problems. `line` and `column` appear for rule-language errors (FR-27); `field` names the JSON field. |
| `traceId` | The same ID appears in the server log, so an error report can be traced. |

### 3.4 Error codes

| HTTP | `code` | Meaning |
|---|---|---|
| 400 | `VALIDATION_FAILED` | Bad JSON, a missing field, or a value out of range. `details` says which. |
| 401 | `UNAUTHORIZED` | Missing or wrong `X-Api-Key`. |
| 404 | `NOT_FOUND` | No such rule, rule-set version, job or active blocklist entry. |
| 405 | `METHOD_NOT_ALLOWED` | The path exists, but not with this HTTP method. |
| 409 | `ALREADY_EXISTS` | A rule with this ID already exists. |
| 409 | `VERSION_CONFLICT` | `baseVersion` isn't the latest version: someone else changed the rule first (§3.5, R4). |
| 409 | `INVALID_MODE_TRANSITION` | That mode change isn't allowed (§3.5, R5). |
| 409 | `RULE_SET_CONFLICT` | `expectedCurrentVersion` doesn't match the active rule set (S1). |
| 409 | `RELOAD_IN_PROGRESS` | A profile reload is already running. |
| 409 | `JOB_NOT_FINISHED` | Results were asked for before the job succeeded. |
| 409 | `BACKTEST_REQUIRED` | **V2:** an assistant-drafted rule needs a finished back-test before `SHADOW` (FR-59). |
| 409 | `BACKFILL_REQUIRED` | **V2:** the rule uses a counter that is still cold and hasn't been backfilled (FR-37). |
| 409 | `RULE_NOT_PUBLISHED` | **V2:** backfill asked for a rule that isn't in the active rule set. |
| 415 | `UNSUPPORTED_MEDIA_TYPE` | The body isn't sent as `application/json`. |
| 422 | `RULE_COMPILE_FAILED` | The rule's condition or segment doesn't compile. `details` has line and column. |
| 422 | `PUBLISH_FAILED` | At least one `SHADOW`/`LIVE` rule doesn't compile. Nothing changed (FR-33). |
| 422 | `PROFILES_REFUSED` | The new profile version is incomplete, or there isn't enough free memory for it. The old profiles stay (P1). |
| 422 | `ASSIST_FAILED` | **V2:** the assistant couldn't produce a rule that compiles. |
| 429 | `JOB_QUEUE_FULL` | Too many back-test or backfill jobs are waiting. A `Retry-After` header says how many seconds to wait. |
| 503 | `NOT_READY` | Startup recovery is still running. |
| 503 | `DEPENDENCY_UNAVAILABLE` | Postgres (or, in V2, the LLM provider) can't be reached. Live decisions go on unchanged. If the connection broke while a change was being saved, check whether it was saved before sending it again. |
| 500 | `INTERNAL` | A bug. Logged with the `traceId`. |

**Why 422 for compile errors?** `400` means "your request is malformed". A rule that doesn't compile is well-formed JSON with a problem in its *content*. `422 Unprocessable Content` says exactly that, so clients can show compiler errors differently from typos in the JSON.

### 3.5 Rules

A rule's fields are defined in [04 Rule language spec §2](04-rule-language-spec.md#2-the-rule-record). Here is the JSON form returned by every rule endpoint:

```json
{
  "id": "ATO_NEW_DEVICE_BIG_AMOUNT",
  "version": 3,
  "checkpoint": "PAYMENT",
  "condition": "device.is_new\n  && txn.amount > 10000",
  "action": "CHALLENGE",
  "mode": "SHADOW",
  "description": "Payment over ₹10,000 from a device that is new for this user.",
  "source": "HUMAN",
  "createdAt": "2026-12-24T10:15:00Z",
  "createdBy": "aira",
  "modeChangedAt": "2026-12-24T11:00:00Z",
  "featurePlan": {
    "counters": [],
    "profileFields": [],
    "requestFields": ["device.is_new", "txn.amount"]
  },
  "rolloutPercent": 100,
  "segment": null
}
```

`rolloutPercent` and `segment` say whom the rule is for ([04 §12.5](04-rule-language-spec.md#125-rollout-and-segments-fr-36)); R4 keeps them and V2-2 changes them. The list (R3) has only `rolloutPercent`. `createdAt` and `createdBy` belong to this version of the rule. `featurePlan` is `null` if a stored rule doesn't compile any more; such a rule can still be read and disabled. The pair functions have the entity `pair`. The counters of outcomes (`success_sum`, `failed_count`, `chargeback_count`) have the `checkpoint` `null`, because an outcome belongs to no checkpoint. `device.blocklisted` and `payee.blocklisted` are listed in `profileFields`: like the profiles, they are what Prahari knows about the device or payee, and not part of the request.

**Important: rule changes take effect only when you publish.** Creating, editing or changing the mode of a rule changes what's stored in Postgres. Live traffic keeps using the active rule set until the next publish (S1) builds a new one. This two-step flow (change, then publish) means several changes can go live together, atomically, and a mistake can be caught before anything is affected.

#### R1. Create a rule

`POST /api/v1/rules` — covers FR-26, FR-27, FR-28, FR-29, FR-46.

The rule is compiled immediately. It is saved only if it compiles. New rules always start in mode `DRAFT`, at version 1.

Request:

```json
{
  "id": "CARD_TEST_TINY_BURST_USER",
  "checkpoint": "PAYMENT",
  "condition": "txn.amount <= 10 && count(user, 1m) >= 5",
  "action": "BLOCK",
  "description": "A tiny payment after 5+ attempts by the same user in the last minute."
}
```

Response `201 Created` (with header `Location: /api/v1/rules/CARD_TEST_TINY_BURST_USER`):

```json
{
  "id": "CARD_TEST_TINY_BURST_USER",
  "version": 1,
  "checkpoint": "PAYMENT",
  "condition": "txn.amount <= 10 && count(user, 1m) >= 5",
  "action": "BLOCK",
  "mode": "DRAFT",
  "description": "A tiny payment after 5+ attempts by the same user in the last minute.",
  "source": "HUMAN",
  "createdAt": "2026-12-24T10:15:00Z",
  "createdBy": "aira",
  "modeChangedAt": "2026-12-24T10:15:00Z",
  "featurePlan": {
    "counters": [
      { "function": "count", "entity": "user", "window": "1m", "checkpoint": "PAYMENT" }
    ],
    "profileFields": [],
    "requestFields": ["txn.amount"]
  },
  "warnings": []
}
```

Errors: `400 VALIDATION_FAILED` (bad ID format, unknown action, missing field), `409 ALREADY_EXISTS`, `422 RULE_COMPILE_FAILED`.

#### R2. Get a rule

`GET /api/v1/rules/{ruleId}` — covers FR-46.

Returns the latest version. Add `?version=2` for an older one.

Response `200 OK`: the rule JSON shown at the top of §3.5.

Errors: `404 NOT_FOUND` (no such rule, or no such version).

#### R3. List rules

`GET /api/v1/rules?mode=LIVE&checkpoint=PAYMENT&limit=50&cursor=...` — covers FR-46.

The newest *rule* comes first, however often it was edited. Filters are optional. `mode` may be repeated (`?mode=LIVE&mode=SHADOW`). Each item is the latest version of a rule, without `featurePlan` to keep the list small.

Response `200 OK`:

```json
{
  "items": [
    {
      "id": "CARD_TEST_TINY_BURST_USER",
      "version": 1,
      "checkpoint": "PAYMENT",
      "action": "BLOCK",
      "mode": "LIVE",
      "description": "A tiny payment after 5+ attempts by the same user in the last minute.",
      "source": "HUMAN",
      "createdAt": "2026-12-24T10:15:00Z"
    }
  ],
  "nextCursor": null
}
```

Errors: `400 VALIDATION_FAILED` (unknown filter value, bad cursor).

#### R4. Edit a rule (creates a new version)

`PUT /api/v1/rules/{ruleId}` — covers FR-32, FR-27, FR-28.

Editing never overwrites. It saves a **new version**; old versions stay forever (FR-32). You can change `condition`, `action` and `description`. `id` and `checkpoint` can't change. `mode` is changed with R5, not here. The rule keeps its current mode, and the new version takes effect at the next publish.

`baseVersion` is the version you started editing from. If someone else saved a newer version in the meantime, the edit is refused with `409 VERSION_CONFLICT` instead of silently overwriting their work. This pattern is called **optimistic concurrency control**: assume nobody else is editing, and detect it if they were.

Request:

```json
{
  "baseVersion": 1,
  "condition": "txn.amount <= 10 && count(user, 1m) >= 4",
  "action": "BLOCK",
  "description": "A tiny payment after 4+ attempts by the same user in the last minute."
}
```

Response `200 OK`: the rule JSON with `"version": 2`. If the rule is `LIVE` or `SHADOW`, `warnings` contains `{"code": "UNPUBLISHED_CHANGE", "message": "This rule is LIVE. The new version takes effect at the next publish."}`.

Errors: `400 VALIDATION_FAILED`, `404 NOT_FOUND`, `409 VERSION_CONFLICT`, `422 RULE_COMPILE_FAILED`.

#### R5. Change a rule's mode

`POST /api/v1/rules/{ruleId}/mode` — covers FR-31, FR-6, FR-59 (V2), FR-37 (V2).

Request:

```json
{
  "mode": "SHADOW",
  "reason": "Ready to watch on real traffic."
}
```

Allowed changes:

| From | To |
|---|---|
| `DRAFT` | `SHADOW`, `DISABLED` |
| `SHADOW` | `LIVE`, `DRAFT`, `DISABLED` |
| `LIVE` | `SHADOW`, `DISABLED` |
| `DISABLED` | `DRAFT`, `SHADOW` |

A rule must pass through `SHADOW` before `LIVE`. `DRAFT → LIVE` and `DISABLED → LIVE` are refused. This makes "watch it on real traffic first" the only path to affecting users.

Extra checks:

- **V2, FR-59:** if the rule was drafted by the assistant, moving it to `SHADOW` needs a back-test of its **current version** with status `SUCCEEDED`. Otherwise `409 BACKTEST_REQUIRED`.
- **V2, FR-37:** moving to `LIVE` is refused with `409 BACKFILL_REQUIRED` if the rule uses a counter that has been kept for less than its window length, or not at all, and hasn't been backfilled (V2-3). Add `"skipBackfill": true` to the request to accept the cold counter on purpose. (In V1 this situation is only a warning at publish, S1.)

Response `200 OK`: the rule JSON with the new `mode` and `modeChangedAt`, plus `"effectiveAfterPublish": true`.

Errors: `400 VALIDATION_FAILED` (unknown mode), `404 NOT_FOUND`, `409 INVALID_MODE_TRANSITION`, `409 BACKTEST_REQUIRED` (V2), `409 BACKFILL_REQUIRED` (V2).

#### R6. Rule history

`GET /api/v1/rules/{ruleId}/history?limit=50&cursor=...` — covers FR-32, FR-46.

Every version and every mode change, newest first.

Response `200 OK`:

```json
{
  "items": [
    {
      "type": "MODE_CHANGED",
      "at": "2026-12-24T12:00:00Z",
      "by": "aira",
      "fromMode": "SHADOW",
      "toMode": "LIVE",
      "reason": "Shadow results look good: 92% of card-testing caught, 0.01% honest affected."
    },
    {
      "type": "VERSION_CREATED",
      "at": "2026-12-24T11:30:00Z",
      "by": "aira",
      "version": 2,
      "condition": "txn.amount <= 10 && count(user, 1m) >= 4",
      "action": "BLOCK",
      "description": "A tiny payment after 4+ attempts by the same user in the last minute.",
      "rolloutPercent": 100
    }
  ],
  "nextCursor": "eyJ0IjoiMjAyNi0xMi0yNFQxMDoxNTowMFoifQ"
}
```

Errors: `404 NOT_FOUND`.

#### R7. Validate a rule (without saving)

`POST /api/v1/rules/validate` — covers FR-27, FR-28, FR-29.

Compiles a rule and returns the result. Nothing is saved. This is what an editor would call on every keystroke. `id` and `action` are optional and only make the messages nicer. An optional `segment` is checked too; an error in it has `"field": "segment"`.

Request:

```json
{
  "id": "MULE_TRY",
  "checkpoint": "PAYMENT",
  "condition": "distinct_payers(user, 1h) > 20",
  "action": "REVIEW"
}
```

Response `200 OK`. A rule that doesn't compile is still a successful *validation*, so the status is 200 with `"valid": false`:

```json
{
  "valid": false,
  "errors": [
    {
      "line": 1,
      "column": 17,
      "message": "distinct_payers() only accepts the entity 'payee', but found 'user'",
      "text": "MULE_TRY:1:17: error: distinct_payers() only accepts the entity 'payee', but found 'user'"
    }
  ],
  "warnings": [],
  "featurePlan": null
}
```

For a valid rule: `"valid": true`, `"errors": []`, and `featurePlan` filled in as in R1.

Errors: `400 VALIDATION_FAILED` (missing `checkpoint` or `condition`).

### 3.6 Rule sets (publish and rollback)

A **rule set** is all `SHADOW` and `LIVE` rules compiled together, with a version number, a feature plan and the configuration (time limit, fallback threshold). Exactly one rule set is active at a time (design doc §10).

#### S1. Publish

`POST /api/v1/rule-sets` — covers FR-33, FR-34, FR-10, FR-19, FR-29.

Compiles every rule whose mode is `SHADOW` or `LIVE` (latest version of each) into a new rule set, saves it in Postgres and swaps it in. New requests use it immediately, with no restart (FR-34). If any rule fails to compile, **nothing changes** (FR-33).

Request (all fields optional):

```json
{
  "comment": "Card-testing rules go live; mule rule to shadow.",
  "config": {
    "timeLimitMs": 20,
    "fallbackThresholdPaise": 200000
  },
  "expectedCurrentVersion": 11
}
```

- `config`: left out → copied from the active rule set. `timeLimitMs` is 1–200. `fallbackThresholdPaise` is 0 or more (FR-10).
- `expectedCurrentVersion`: if given and it isn't the active version, the publish is refused with `409 RULE_SET_CONFLICT`. This stops two people overwriting each other's publishes.

Response `201 Created`:

```json
{
  "version": 12,
  "publishedAt": "2026-12-24T12:00:00Z",
  "publishedBy": "aira",
  "comment": "Card-testing rules go live; mule rule to shadow.",
  "languageVersion": 1,
  "rollbackOf": null,
  "config": { "timeLimitMs": 20, "fallbackThresholdPaise": 200000 },
  "summary": { "live": 8, "shadow": 3 },
  "rules": [
    { "id": "CARD_TEST_TINY_BURST_USER", "version": 2, "mode": "LIVE", "rolloutPercent": 100 },
    { "id": "MULE_MANY_PAYERS", "version": 1, "mode": "SHADOW", "rolloutPercent": 100 }
  ],
  "featurePlan": {
    "PAYMENT": {
      "read": [
        { "function": "count", "entity": "user", "window": "1m", "checkpoint": "PAYMENT" },
        { "function": "distinct_payers", "entity": "payee", "window": "1h", "checkpoint": "PAYMENT" }
      ],
      "add": [
        { "function": "count", "entity": "user", "window": "1m", "checkpoint": "PAYMENT" },
        { "function": "distinct_payers", "entity": "payee", "window": "1h", "checkpoint": "PAYMENT" }
      ],
      "profileFields": ["profile.payee.account_age_days", "profile.payee.is_merchant"]
    },
    "ADD_PAYEE": { "read": [], "add": [], "profileFields": [] }
  },
  "warnings": [
    {
      "code": "COLD_COUNTER",
      "message": "distinct_payers(payee, 1h) at PAYMENT was not kept before this publish. It starts at 0 and is fully warm after 1 hour.",
      "rules": ["MULE_MANY_PAYERS"]
    }
  ]
}
```

The `read` and `add` lists are explained in [04 Rule language spec §9.5](04-rule-language-spec.md#95-stage-5-the-feature-plan-fr-29). Other warnings: `EMPTY_RULE_SET` (no `SHADOW` or `LIVE` rules: every decision will be `ALLOW`).

Errors: `400 VALIDATION_FAILED` (config out of range), `409 RULE_SET_CONFLICT`, `422 PUBLISH_FAILED` (`details` lists every failing rule with line and column), `503 DEPENDENCY_UNAVAILABLE`.

#### S2. List rule sets

`GET /api/v1/rule-sets?limit=50&cursor=...` — covers FR-35, FR-46.

Response `200 OK`:

```json
{
  "items": [
    {
      "version": 12,
      "publishedAt": "2026-12-24T12:00:00Z",
      "publishedBy": "aira",
      "comment": "Card-testing rules go live; mule rule to shadow.",
      "summary": { "live": 8, "shadow": 3 },
      "rollbackOf": null,
      "active": true
    }
  ],
  "nextCursor": null
}
```

#### S3. Get one rule set

`GET /api/v1/rule-sets/{version}` or `GET /api/v1/rule-sets/current` — covers FR-4, FR-35, FR-46.

Response `200 OK`: the same shape as the S1 response (without `warnings`), plus `"active": true|false`. Each entry in `rules` also includes the compiled `condition` text, the `action`, and the `segment` if there is one, so a rule set is readable on its own.

Errors: `404 NOT_FOUND`.

#### S4. Roll back

`POST /api/v1/rule-sets/{version}/rollback` — covers FR-35.

Makes an earlier rule set active again. It does this by publishing a **new** rule set whose rules and config are copied exactly from version `{version}`. So rolling back from 12 to 9 creates version 13, a copy of 9, with `"rollbackOf": 9`. Why a new version instead of re-activating 9? Version numbers then always increase with time, "the latest version is the active one" stays true (the design doc's startup rule, §10), and the history shows the rollback as its own event.

Request:

```json
{ "comment": "Rule set 12 blocks too many honest users. Back to 9." }
```

Response `201 Created`: the S1 response shape, for the new version (`"version": 13`, `"rollbackOf": 9`). `warnings` always includes:

```json
{
  "code": "RULES_DIFFER_FROM_ACTIVE",
  "message": "The stored rules and modes did not change with this rollback. The next normal publish will build from them again unless you edit them first."
}
```

Rollback restores the *active rule set*, not the rule records. That is deliberate: rollback is an emergency button that must be instant and can't fail on compile errors, because version 9's rules already compiled once.

Errors: `404 NOT_FOUND`, `409 RULE_SET_CONFLICT` (if `expectedCurrentVersion` is sent and doesn't match), `503 DEPENDENCY_UNAVAILABLE`.

### 3.7 Back-tests

A **back-test** replays past traffic from the journal against candidate rules and reports what they would have done (FR-42, design doc §8). It runs as a background **job** on the low-priority back-test worker, with its own private counters, so live decisions aren't slowed (FR-43).

Jobs run one at a time, first come first served. Up to 10 can wait in the queue.

#### B1. Start a back-test

`POST /api/v1/backtests` — covers FR-42, FR-43.

Request:

```json
{
  "from": "2026-12-20T00:00:00Z",
  "to": "2026-12-21T00:00:00Z",
  "rules": [
    { "ruleId": "CARD_TEST_TINY_BURST_USER", "version": 2 },
    {
      "inline": {
        "id": "MULE_TRY_15",
        "checkpoint": "PAYMENT",
        "condition": "distinct_payers(payee, 1h) >= 15 && !saturated(payee, 1h)",
        "action": "REVIEW"
      }
    }
  ],
  "replayMode": "AUTO",
  "labelsFile": "labels-2027-04-01T10-15-00Z-s42.csv"
}
```

| Field | Rule |
|---|---|
| `from`, `to` | Required. The range is `[from, to)` in receive times, which come from Prahari's own clock. That clock never goes backwards, so it can be slightly ahead of the computer's: a request from the last milliseconds before `to` may count as after it. `to` can't be in the future, and `from` can't be older than the journal's retention (7 days). |
| `rules` | 1 to 50 entries. Each is either a saved rule (`ruleId`, optional `version`, default latest) or an `inline` rule that isn't saved anywhere. |
| `replayMode` | `AUTO` (default) or `FACTS` (design doc §8). `AUTO` takes every fact from the journal that was recorded there, and rebuilds only counters that weren't. With `FACTS`, the job fails instead of rebuilding a counter. Which facts are missing is known only after reading the range, so this shows in the job, not in the answer to this call. |
| `labelsFile` | Optional. The name of a simulator labels file (FR-49), for example `labels-2027-04-01T10-15-00Z-s42.csv`. Only a plain file name is accepted (no `/`, `\` or `..`). It's looked up in the configured labels folder, so the API can't be used to read other files. Labels are read only to build the report; they never enter the decision engine or the journal (FR-49). Without it, the report has match counts only. |

Counters that must be rebuilt are warmed up from before `from`, by the length of their window (design doc §8). If that is older than the oldest journal segment, the job still runs and the result carries a `COUNTERS_NOT_WARM` warning.

Response `202 Accepted` (the job has been queued, not finished; header `Location: /api/v1/backtests/bt_000042`):

```json
{
  "jobId": "bt_000042",
  "status": "QUEUED",
  "createdAt": "2026-12-24T12:05:00Z",
  "createdBy": "aira",
  "positionInQueue": 1
}
```

Errors: `400 VALIDATION_FAILED` (bad range, too many rules, bad labels file name), `404 NOT_FOUND` (saved rule or version doesn't exist, or labels file not found), `422 RULE_COMPILE_FAILED` (an inline rule), `429 JOB_QUEUE_FULL`.

#### B2. Get job status

`GET /api/v1/backtests/{jobId}` — covers FR-42.

Response `200 OK`:

```json
{
  "jobId": "bt_000042",
  "status": "RUNNING",
  "from": "2026-12-20T00:00:00Z",
  "to": "2026-12-21T00:00:00Z",
  "createdAt": "2026-12-24T12:05:00Z",
  "createdBy": "aira",
  "startedAt": "2026-12-24T12:05:01Z",
  "finishedAt": null,
  "progressPercent": 37,
  "eventsProcessed": 1598400,
  "replayMode": null,
  "failureMessage": null
}
```

`status` is one of `QUEUED`, `RUNNING`, `SUCCEEDED`, `FAILED`, `CANCELLED`. On `FAILED`, `failureMessage` says why (for example that the job needs more memory than it may use). `replayMode` is what was needed in the end, so it is `null` until the job succeeds. `eventsProcessed` counts journal records read, warm-up and both passes included.

Errors: `404 NOT_FOUND`.

#### B3. Get results

`GET /api/v1/backtests/{jobId}/results` — covers FR-42.

Response `200 OK`:

```json
{
  "jobId": "bt_000042",
  "range": { "from": "2026-12-20T00:00:00Z", "to": "2026-12-21T00:00:00Z" },
  "replayMode": "RECOMPUTE",
  "requestsReplayed": 4320000,
  "fallbacks": 0,
  "labelsUsed": true,
  "rules": [
    {
      "ruleId": "MULE_TRY_15",
      "version": null,
      "checkpoint": "PAYMENT",
      "action": "REVIEW",
      "evaluated": 4300000,
      "matched": 1840,
      "errors": 0,
      "matchedAmountPaise": 920000000,
      "fraudCaught": 1702,
      "fraudTotal": 2100,
      "honestAffected": 138,
      "honestTotal": 4297900,
      "scenarios": [
        { "scenario": "MONEY_MULE", "fraud": true, "requests": 1900, "matched": 1702, "incidents": 48, "incidentsCaught": 48 },
        { "scenario": "SMALL_SHOP", "fraud": false, "requests": 21000, "matched": 138, "incidents": 0, "incidentsCaught": 0 }
      ],
      "counters": [
        { "counter": "distinct_payers(payee, 1h) at PAYMENT", "source": "LIVE" }
      ],
      "sampleRequestIds": ["pay-20261220-004211", "pay-20261220-004390"]
    }
  ],
  "allRules": { "evaluated": 4320000, "matched": 1840, "errors": 0, "...": "the same numbers as one rule" },
  "warnings": [ { "code": "UNLABELLED_REQUESTS", "message": "..." } ]
}
```

- `matched` is how many requests the rule would have matched, out of the `evaluated` ones at its checkpoint. `errors` is how many it failed on, for example by dividing by zero.
- `fraudCaught`, `fraudTotal`, `honestAffected`, `honestTotal` and `scenarios` appear only when `labelsUsed` is `true`. Totals count labelled requests at the rule's checkpoint in the range.
- An *incident* is one simulated attack of many requests. It counts as caught if the rule matched at least one of them.
- `allRules` treats all candidates as one rule: a request that several of them matched counts once.
- `fallbacks` requests are part of `requestsReplayed` and of no other number, because no rule ran on them.
- `counters[].source` is `LIVE` when every value came from the journal, so it is exactly what live decisions saw. It's `RECOMPUTED_NOT_LIVE` when it wasn't recorded in the whole range, so it was rebuilt in global-sequence order (design doc §8).
- `sampleRequestIds` lists up to 20 matched requests, for spot checks.

| Warning code | Meaning |
|---|---|
| `COUNTERS_NOT_WARM` | A counter had to be rebuilt, and the journal starts too late to warm it up. |
| `FALLBACKS_LEFT_OUT` | Some requests got a fallback answer. |
| `UNLABELLED_REQUESTS` | Some requests aren't in the labels file. If none are, there are no fraud numbers at all. |
| `PROFILES_GONE` | A profile version isn't available any more, so fields that no live rule read have their default values. |
| `UNKNOWN_RULE_SET` | Decisions were made with a rule set that Prahari can't use any more, so their counters were rebuilt. |
| `NO_JOURNAL_FILE` | For some hours there is no journal file: no requests came, or somebody deleted it. |
| `JOURNAL_DAMAGED` | Some records couldn't be read. |
| `NO_REQUESTS` | The range is empty. |

Errors: `404 NOT_FOUND`, `409 JOB_NOT_FINISHED` (status isn't `SUCCEEDED`).

#### B6. Get the results as a report

`GET /api/v1/backtests/{jobId}/report` — covers FR-42.

The same numbers as Markdown tables (`text/markdown`), for people: which rule catches what, and whom it bothers ([10 Simulator spec](10-simulator-spec.md) §11). Errors as in B3.

#### B4. List back-tests

`GET /api/v1/backtests?status=SUCCEEDED&limit=50&cursor=...` — covers FR-46.

Response `200 OK`: `{ "items": [ <B2 status objects> ], "nextCursor": null }`.

#### B5. Cancel a back-test

`POST /api/v1/backtests/{jobId}/cancel` — covers FR-43.

Stops a queued or running job. A running one stops within about a second. Response `200 OK`: the B2 status object with `"status": "CANCELLED"`. Cancelling a finished job is allowed and changes nothing.

Errors: `404 NOT_FOUND`.

### 3.8 Profiles

#### P1. Reload profiles

`POST /api/v1/profiles/reload` — covers FR-22, FR-23, FR-24.

Loads all profiles from Postgres into a new in-memory profile set, then swaps it in atomically (FR-23). Decisions in progress finish on the old set. The call returns when the swap is done. If loading fails, the old profiles stay active.

Request: empty body.

Response `200 OK`:

```json
{
  "profileVersion": 6,
  "previousVersion": 5,
  "users": 200000,
  "payees": 45000,
  "loadedInMs": 3120,
  "loadedAt": "2026-12-24T02:00:03Z"
}
```

If the newest version is already in use, nothing is loaded and `profileVersion` equals `previousVersion`.

Errors: `409 RELOAD_IN_PROGRESS`, `422 PROFILES_REFUSED`, `503 DEPENDENCY_UNAVAILABLE`.

#### P2. Current profile version

`GET /api/v1/profiles/version` — covers FR-24.

Response `200 OK`:

```json
{
  "profileVersion": 6,
  "users": 200000,
  "payees": 45000,
  "loadedAt": "2026-12-24T02:00:03Z"
}
```

### 3.9 Hot keys

#### K1. Hot keys

`GET /api/v1/hot-keys` — covers FR-56.

The users, devices and payees that took the largest part of each shard's messages in the last full 10 seconds. At most 10 per shard, the hottest first. The metric `prahari_hot_key_share` shows the same shares without the IDs.

Response `200 OK`:

```json
{
  "items": [
    { "shard": 3, "entity": "PAYEE", "id": "M0000001", "share": 0.31, "split": false },
    { "shard": 0, "entity": "USER", "id": "U0004711", "share": 0.02, "split": false }
  ]
}
```

`share` is a lower limit: the key had at least this part of the shard's messages. `split` is `true` for a payee whose counters are spread over all shards. Such payees are named in the server's configuration (`prahari.split-payees`, or `PRAHARI_SPLIT_PAYEES`), which is read at the start.

Errors: `503 NOT_READY`.

### 3.10 Blocklist

The devices and payees of confirmed frauds (FR-54). A rule can ask for them with `device.blocklisted` and `payee.blocklisted`. Only the outcome feed (§4) adds entries, so there is no endpoint for that. Being on the list does nothing by itself: a live rule decides what happens.

#### L1. List the blocklist

`GET /api/v1/blocklist?kind=PAYEE&id=P123&limit=50&cursor=...` — covers FR-54.

`kind` is `DEVICE` or `PAYEE`. Both `kind` and `id` are optional. Only active entries are listed, the newest first (§3.2).

Response `200 OK`:

```json
{
  "items": [
    {
      "entryId": "17",
      "kind": "PAYEE",
      "id": "P123",
      "requestId": "pay-20261230-0042",
      "addedAt": "2026-12-30T10:15:31.204518Z"
    }
  ],
  "nextCursor": null
}
```

`requestId` is the payment that turned out to be a fraud.

Errors: `400 VALIDATION_FAILED`, `503 DEPENDENCY_UNAVAILABLE`.

#### L2. Remove an entry

`DELETE /api/v1/blocklist/{entryId}` — covers FR-54.

For a device or payee that got on the list by mistake. It counts from the next decision on. Unlike a rule change, it needs no publish. The audit log keeps who did it. The payment that brought the entry can't bring it back, even if its outcome is read a second time. Another confirmed fraud can.

Response `200 OK`: the removed entry, as in L1.

Errors: `404 NOT_FOUND` (no such entry, or it is already removed), `503 DEPENDENCY_UNAVAILABLE`.

### 3.11 Health

#### H1. Health

`GET /api/v1/health` — covers FR-46. **No API key needed**, so monitoring tools can call it. It shows status and version numbers only, never rule contents or data.

Response `200 OK` when `status` is `UP` or `DEGRADED`; `503` when `STARTING` or `DOWN`:

```json
{
  "status": "UP",
  "decisionPort": "OPEN",
  "recovery": { "state": "DONE", "progressPercent": 100, "tookMs": 41200 },
  "ruleSetVersion": 12,
  "profileVersion": 6,
  "journal": { "lagMs": 3 },
  "postgres": "UP"
}
```

| `status` | Meaning |
|---|---|
| `STARTING` | Prahari loads its rules, replays the journal or warms up. The decision port is closed. |
| `UP` | Everything is working. |
| `DEGRADED` | Decisions are still served, but something needs attention: the journal writer is more than 1 second behind, a shard hangs (so many decisions are fallbacks), or Postgres is unreachable (so admin changes fail). |
| `DOWN` | Decisions can't be served: a shard or the journal thread has died. |

`recovery.progressPercent` grows with each hourly journal file. `recovery.tookMs` is the time for reading the journal only; the metric `prahari_recovery_duration_seconds` has every phase and the total. `postgres` is checked in the background every 2 seconds, so this open endpoint never waits for the database and can't be used to flood it. `decisionPort` is `OPEN` or `CLOSED`.

Prometheus metrics are at `/actuator/prometheus` on the same port (design doc §15). They are described in [11 Observability](11-observability.md).

---

## 4. The outcome feed (Kafka)

Prahari decides before a payment is made. What became of the payment is known later: it succeeded, it failed, the customer took the money back (a **chargeback**), or an analyst confirmed a fraud. The payment system tells Prahari through a Kafka topic (FR-52). Prahari counts these events, so that rules can ask, for example, "how many payments of this user failed in the last hour?" ([04 §7](04-rule-language-spec.md)).

The feed is optional. Set `PRAHARI_KAFKA_SERVERS` (or `prahari.outcomes.bootstrap-servers`) to switch it on, for example to `localhost:9092`. Without it, or while Kafka is away, decisions go on; the counters of outcomes just hear nothing new.

| | |
|---|---|
| **Topic** | `payment-outcomes`, any number of partitions up to 65,536 |
| **Message key** | Not used by Prahari. Take the `userId`, so that the events of one user stay in order. |
| **Message value** | One JSON object in UTF-8, as below |
| **Unusable messages** | Copied unchanged to `payment-outcomes.dlq` (a "dead letter queue"), then skipped |

```json
{
  "requestId": "pay-20261230-0042",
  "outcome": "CHARGEBACK",
  "eventTime": "2026-12-30T08:15:30.250Z",
  "userId": "U42",
  "deviceId": "D-U42",
  "payeeId": "P123",
  "amountPaise": 250000
}
```

| Field | Required | Rules |
|---|---|---|
| `requestId` | yes | The `request_id` of the decision. Prahari doesn't check that it knows it. |
| `outcome` | yes | `SUCCESS`, `FAILED`, `CHARGEBACK` or `FRAUD_CONFIRMED` |
| `eventTime` | yes | When it happened, ISO-8601 with a time zone. Counters use this time, not the time of arrival (FR-55). At most 5 minutes in the future. |
| `userId`, `payeeId` | yes | As in `DecideRequest` (§2.2) |
| `deviceId` | no | As in `DecideRequest`. Leave it out if it isn't known; then no device counter changes. |
| `amountPaise` | yes | 1 to 10¹², a whole number |

Unknown fields are ignored, so the sender may add some.

What happens with each outcome:

| `outcome` | Counter | Blocklist |
|---|---|---|
| `SUCCESS` | `success_sum` grows by the amount | |
| `FAILED` | `failed_count` grows by 1 | |
| `CHARGEBACK` | `chargeback_count` grows by 1 | |
| `FRAUD_CONFIRMED` | | The device and the payee are added (§3.10) |

**How often does a message count?** Exactly once per place in the topic, also after a crash: the outcome and its place are one journal record ([03 §14.3](03-design-doc.md)). If the *sender* writes the same outcome twice, it is two messages, and both count. So the sender should use an idempotent producer and send each outcome once.

**Late events.** An event of two hours ago counts for the 24-hour window, but not for shorter ones. An event of more than 24 hours ago is only journaled. A `FRAUD_CONFIRMED` always works, however late it is.

**Do not delete and create the topic again** while keeping the journal. The places in the journal belong to the old topic, so outcomes of the new one could be skipped or counted twice.

---

## 5. V2 endpoints

The assistant (V2-1) is a design and **not built**. It may come later ([plan](13-implementation-plan.md) §2).

#### V2-1. Draft a rule with the LLM assistant

`POST /api/v1/rules/assist` — covers FR-58, FR-59 (design doc §14.5).

Request:

```json
{
  "id": "ASSIST_MULE_YOUNG_PAYEE",
  "checkpoint": "PAYMENT",
  "description": "Flag payments to accounts younger than a week that more than 15 different people paid in the last hour, but skip merchants.",
  "backtest": { "from": "2026-12-23T00:00:00Z", "to": "2026-12-24T00:00:00Z" }
}
```

`backtest` is optional; the default is the last 24 hours.

What happens: the server sends the LLM the rule-language spec, the feature catalog and examples. It compiles the result. If that fails, it retries **once**, giving the LLM the compiler's error. A rule that compiles is saved as `DRAFT` with `"source": "ASSISTANT"`, and a back-test job is started for it automatically.

Response `201 Created`:

```json
{
  "rule": {
    "id": "ASSIST_MULE_YOUNG_PAYEE",
    "version": 1,
    "checkpoint": "PAYMENT",
    "condition": "profile.payee.account_age_days < 7\n  && distinct_payers(payee, 1h) > 15\n  && !profile.payee.is_merchant",
    "action": "REVIEW",
    "mode": "DRAFT",
    "description": "Flag payments to accounts younger than a week that more than 15 different people paid in the last hour, but skip merchants.",
    "source": "ASSISTANT",
    "createdAt": "2026-12-24T12:30:00Z",
    "createdBy": "aira"
  },
  "compileAttempts": 1,
  "backtestJobId": "bt_000043",
  "warning": "This rule was written by an AI. Read it carefully and check the back-test before moving it to SHADOW. It can never go straight to LIVE."
}
```

It can't go straight to `LIVE`: mode changes must go through `SHADOW` (R5), and `SHADOW` needs a finished back-test (FR-59).

Errors: `400 VALIDATION_FAILED`, `409 ALREADY_EXISTS`, `422 ASSIST_FAILED` (no compiling rule after the retry; `details` has the last compiler error), `503 DEPENDENCY_UNAVAILABLE` (LLM provider unreachable).

#### V2-2. Set rollout and segment

`PUT /api/v1/rules/{ruleId}/rollout` — covers FR-36 (design doc §14.1).

Sets `rolloutPercent` and `segment` ([04 §2.2](04-rule-language-spec.md#22-fields-written-by-the-analyst)). Everything else stays as it is. Like any edit, it creates a new rule version and takes effect at the next publish. It has its own endpoint because rollouts change often (1% → 10% → 100%), and each step should be easy to see in the history.

Request:

```json
{
  "baseVersion": 3,
  "rolloutPercent": 10,
  "segment": "txn.merchant_category == \"P2P\""
}
```

Both values are set every time. `rolloutPercent` is required, and without a `segment` (or with `null`) the rule has none afterwards.

Response `200 OK`: the rule JSON with `"version": 4`.

Errors: `400 VALIDATION_FAILED` (percent missing or outside 0–100), `404 NOT_FOUND`, `409 VERSION_CONFLICT`, `422 RULE_COMPILE_FAILED` (for example, the segment uses a counter, which isn't allowed).

#### V2-3. Start a backfill

`POST /api/v1/backfills` — covers FR-37 (design doc §14.4).

Fills the cold counters of a rule from the journal. The job runs on the back-test worker and sends the missing values to the live shards. The rule must already be in the active rule set (usually as `SHADOW`), because only then are its counters being kept live. If the active rule set has an older version of the rule than the newest one, the counters of the older version are filled.

A job that is interrupted by a restart begins again by itself. Running a backfill twice does no harm: only what is missing is added.

Request:

```json
{ "ruleId": "MULE_MANY_PAYERS_P2P" }
```

Response `202 Accepted`:

```json
{
  "jobId": "bf_000007",
  "ruleId": "MULE_MANY_PAYERS_P2P",
  "status": "QUEUED",
  "counters": [
    { "function": "distinct_payers", "entity": "payee", "window": "1h", "checkpoint": "PAYMENT" }
  ],
  "eventsProcessed": 0,
  "keysFilled": 0,
  "startedAt": null,
  "finishedAt": null,
  "failureMessage": null
}
```

For a counter of outcomes, `checkpoint` is `null`.

If none of the rule's counters are cold, there is nothing to do and no job: the response is `200 OK` with `"jobId": null`, `"status": "SUCCEEDED"` and an empty `counters` list.

Errors: `404 NOT_FOUND`, `409 RULE_NOT_PUBLISHED`, `429 JOB_QUEUE_FULL`.

#### V2-4. Get backfill status

`GET /api/v1/backfills/{jobId}` — covers FR-37.

Response `200 OK`:

```json
{
  "jobId": "bf_000007",
  "ruleId": "MULE_MANY_PAYERS_P2P",
  "status": "SUCCEEDED",
  "counters": [
    { "function": "distinct_payers", "entity": "payee", "window": "1h", "checkpoint": "PAYMENT" }
  ],
  "eventsProcessed": 184220,
  "keysFilled": 5310,
  "startedAt": "2026-12-24T13:00:00Z",
  "finishedAt": "2026-12-24T13:00:42Z",
  "failureMessage": null
}
```

- `status` is `QUEUED`, `RUNNING`, `SUCCEEDED` or `FAILED`. The numbers are filled in at the end.
- `keysFilled` counts each counter of each key: one payee with two new counters is two.
- A job fails if another publish takes a counter away, or makes it start again, while the job runs. `failureMessage` says what to do.

Errors: `404 NOT_FOUND`.

---

## 6. Versioning policy

**Versioning** decides what happens when an API changes. The rule of thumb is simple: **never break a working caller without warning.**

### 6.1 Decision API (gRPC)

- The version is the protobuf **package**: `prahari.v1`.
- **Allowed inside v1** (old callers keep working):
  - adding a new field, with a **new** field number;
  - adding a new enum value;
  - adding a new RPC;
  - new reason codes (they are plain strings, and appear whenever analysts add rules).
- **Never allowed:**
  - changing a field's number or type;
  - reusing the number of a deleted field. Deleted fields are marked `reserved` in the `.proto` so nobody can reuse them by accident;
  - changing what an existing field means (for example, rupees instead of paise).
- **Callers must:** ignore fields they don't know (protobuf does this automatically), treat an unknown `Action` value as `ACTION_REVIEW` (the safe middle), and never hard-code the list of reason codes.
- **A breaking change** means a new package, `prahari.v2`, served next to `prahari.v1` on the same port until all callers have moved.

### 6.2 Admin API (REST)

- The version is the URL prefix: `/api/v1`.
- **Allowed inside v1:** new endpoints, new optional request fields, new response fields, new error `code` values, new values in response enums (clients must tolerate values they don't know).
- **Breaking** (needs `/api/v2`, with `/api/v1` kept running during the move): removing or renaming a field, changing a field's type or meaning, making an optional field required, changing an endpoint's success status code.
- Deprecated items are marked in this document and in the release notes before they are removed.

### 6.3 Outcome feed

New optional fields may come at any time, because unknown ones are ignored. A new value of `outcome` needs a Prahari that knows it first; an older one puts such messages into the dead letter queue.

### 6.4 The rule language

The rule language has its own version number, recorded in every rule set (`languageVersion`). Its rules are in [04 Rule language spec §15](04-rule-language-spec.md#15-language-versioning).

---

## 7. Requirement coverage

| Requirement | Where |
|---|---|
| FR-1, FR-2, FR-3, FR-4 | §2.1, §2.3 (`Decide`) |
| FR-5 | §2.1 (`rule_set_version`: one per decision) |
| FR-6 | R5, S1 (shadow rules run, never in `reason_codes`) |
| FR-7, FR-8, FR-9 | §2.1, §2.3, §2.4 (fallback is `OK`), §2.6 |
| FR-10 | S1 (`config`) |
| FR-11, FR-12, FR-13 | §2.5 |
| FR-19, FR-29 | R1, R7, S1 (`featurePlan`) |
| FR-22, FR-23, FR-24 | P1, P2, §2.1 (`profile_version`) |
| FR-26, FR-27, FR-28 | R1, R4, R7, §3.3 |
| FR-31 | R5 |
| FR-32 | R4, R6 |
| FR-33, FR-34 | S1 |
| FR-35 | S2, S3, S4 |
| FR-36 | V2-2 |
| FR-37 (V2) | R5, V2-3, V2-4 |
| FR-42, FR-43 | B1 to B5 |
| FR-46 | all of §3 |
| FR-52, FR-53, FR-55 | §4 |
| FR-54 | L1, L2, §4 |
| FR-56 | K1 |
| FR-47 | §3.1 |
| FR-58, FR-59 (V2) | V2-1, R5 |

---

## Decisions made in this document

These are gaps the earlier docs left open. Each is the smallest sensible choice. Please review.

1. **Proto enum names are prefixed** (`CHECKPOINT_PAYMENT`, `ACTION_BLOCK`, `FALLBACK_REASON_TIMEOUT`), following protobuf style, with a `..._UNSPECIFIED = 0` value that is never valid. Elsewhere checkpoints are just `PAYMENT` / `ADD_PAYEE`. The Java package is `prahari.grpc.v1`.
2. **`DecideResponse` has an extra field, `idempotent_replay`**, so callers and tests can see that an answer came from the cache.
3. **Field limits:** IDs are 1–64 characters from `A-Z a-z 0-9 . _ : -`. `amount_paise` is 1 to 10¹² at `PAYMENT` and must be 0 at `ADD_PAYEE`. `merchant_category` is at most 32 characters and empty at `ADD_PAYEE`. `metadata` has at most 16 entries. Messages are at most 64 KB.
4. **`metadata` is journaled but not visible to rules**, so the feature catalog stays a closed, checked list. `client_time` is informational only and never used for counters.
5. **"Same payload" for idempotency** compares checkpoint, user, device, payee, amount, category and both `is_new` flags. It ignores `client_time` and `metadata`.
6. **Invalid requests aren't cached, counted or journaled. Idempotent repeats aren't journaled again** (a metric counts them).
7. **Known limit stated openly:** a retry of a decision lost in the last ~5 ms before a crash (NFR-5) is treated as new after restart.
8. **The server ignores the client's gRPC deadline when deciding.** It always uses its own time limit and finishes the decision even if the caller gave up or cancelled. Recommended client deadline: 50 ms.
9. **Unexpected server bugs return `INTERNAL`**, not a fallback. FR-8 defines fallbacks only for timeout and overload. Callers apply the same fallback rule themselves (`CLIENT_FALLBACK`) when no answer arrives.
10. **Client retry policy:** only on `UNAVAILABLE` and `DEADLINE_EXCEEDED`, at most 2 retries, about 5 ms and 10 ms backoff with ±50% jitter.
11. **`decision_id` is opaque.** In V1 it is the global sequence number as text. Each boot starts the sequence at max(last journal sequence + 1, current time in microseconds), so IDs stay unique even after a crash loses the last few journal records.
12. **The V1 decision API has no authentication** and must listen on a private network. This needs confirming in [12 Security and privacy](12-security-and-privacy.md).
13. **Admin API keys are `name:SHA-256-hash` pairs** configured outside the repo (environment variable or external config file, read at startup; no Postgres table), as in [12 Security and privacy](12-security-and-privacy.md) §6. The name is recorded as the author of changes. `GET /health` needs no key.
14. **During startup recovery**, the admin port is open. `/health` reports progress, and every other endpoint returns `503 NOT_READY`.
15. **Changes take effect only at publish.** Create, edit, mode change and rollout change update Postgres only. Editing a `LIVE` rule keeps it `LIVE`; the new version goes live at the next publish, with a warning.
16. **Edits use optimistic concurrency** (`baseVersion`, `409 VERSION_CONFLICT`). Publish accepts an optional `expectedCurrentVersion`.
17. **Mode transitions:** a rule must pass through `SHADOW` before `LIVE`. `DRAFT → LIVE` and `DISABLED → LIVE` are refused.
18. **Compile errors use HTTP 422.** Validate returns 200 with `"valid": false`.
19. **Rollback publishes a new rule-set version** copied from the old one (`rollbackOf`). It doesn't re-activate the old number, so "latest = active" stays true. Rollback doesn't change the stored rule records, and it warns about that.
20. **Publish config limits:** `timeLimitMs` 1–200. `fallbackThresholdPaise` ≥ 0. Missing config is copied from the active rule set.
21. **Back-tests:** one job runs at a time, up to 10 wait in a queue (`429 JOB_QUEUE_FULL` beyond that), up to 50 rules per job, and the range is at most the journal retention. A `replayMode` choice (`AUTO`, `FACTS`). There is no forced `RECOMPUTE`: recorded values are what a recompute reproduces anyway (FR-41), only slower. Labels are a plain file name inside a configured folder. Results include up to 20 sample request IDs. A cancel endpoint exists.
22. **Profile reload is synchronous** and returns the new version. A second reload while one is running gets `409`.
23. **Health statuses** are `STARTING`, `UP`, `DEGRADED` and `DOWN`. `DEGRADED` means the journal is more than 1 s behind, a shard hangs or Postgres is unreachable.
24. **V2 rollout has its own endpoint** (`PUT /rules/{id}/rollout`) that still creates a new rule version.
25. **Requests with unknown fields are refused**, while clients must ignore unknown fields in answers. A typo in a publish would otherwise be ignored without a word.
26. **"Active" means what the engine runs**, not the newest row in Postgres. The two differ only after a publish whose commit worked but whose answer got lost.
27. **V2 assistant rules** need a `SUCCEEDED` back-test of their current version before `SHADOW`. The default back-test range is the last 24 hours.
28. **V2 backfill gate:** moving to `LIVE` is refused while a needed counter is younger than its window and not backfilled, unless `skipBackfill: true` is sent. Backfill is only for rules already in the active rule set.
29. **Pagination is cursor-based:** `limit` 1–200, default 50, newest first.
30. **Reason codes are never shown to end users.** Rule IDs are descriptive (04's format), so callers keep reason codes internal (§2.7).
31. **`FALLBACK_OVERLOAD` covers both a full shard queue and a full journal queue** (design doc §11).
32. **Only confirmed frauds put somebody on the blocklist.** Adding by hand is left out: whoever confirms a fraud reports it through the feed, so every entry names the payment behind it. Removing by hand exists, because a wrong entry blocks an innocent payee.
