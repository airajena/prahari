# 04 · Rule language spec

> **What is this document?**
> The full definition of the small language fraud analysts use to write Prahari rules: what a rule looks like, what you may write in a condition, what every word means, how the compiler checks it, and what errors look like.
> Often called a **language spec** or **DSL spec** (DSL = domain-specific language, a language made for one job). It is a kind of **interface spec**: the contract between the people who write rules and the engine that runs them. If the spec and the code disagree, one of them has a bug.

| | |
|---|---|
| **Status** | Draft v1 |
| **Owner** | Aira Jena |
| **Last updated** | 2026-12-24 |
| **Requirements** | FR-2, FR-3, FR-6, FR-17, FR-19, FR-21, FR-25 to FR-31, FR-36, FR-53, FR-54 in the [requirements spec](02-requirements-spec.md) |
| **Design** | [Design doc §7 (counters)](03-design-doc.md#7-counters-in-detail), [§10 (rules)](03-design-doc.md#10-rules-lifecycle-and-hot-swap), [§14.1 (rollout)](03-design-doc.md#141-gradual-rollout-fr-36) |

New words are explained the first time they appear. Everything else is in the [glossary](glossary.md).

---

## 1. What the language is for

A **rule** is one if-then statement: "if *this condition* is true, then take *this action*". For example:

```
device.is_new && txn.amount > 10000      →  CHALLENGE
```

In plain English: "if the payment comes from a new device and is over ₹10,000, ask the user to prove it's them."

The rule language is the part on the left: the **condition**. It is deliberately tiny. It has:

- numbers, text, true/false and time windows (`1h`);
- facts about the request (`txn.amount`), the user's profile (`profile.user.account_age_days`) and recent activity (`count(user, 1h)`);
- comparisons (`>`, `==`), arithmetic (`+ - * /`), logic (`&&`, `||`, `!`) and lists (`in [...]`).

It has **no** loops, no variables, no functions you can define, and no way to read files or call the network. That is on purpose: a rule can never hang, crash the engine, or do anything except answer true or false (FR-30). See [ADR-004](adr/ADR-004-own-rule-language.md) for why Prahari has its own language instead of using an existing one like SpEL or JavaScript.

**Design goals, in priority order:**

1. **Safe.** A bad rule can be wrong, but it cannot hurt the engine.
2. **Checked before it runs.** Typos, wrong types and impossible windows are caught when the rule is saved, with a line and column (FR-27, FR-28), not at 2 a.m. on live traffic.
3. **Readable by analysts.** It looks like the conditions people already write in spreadsheets and SQL.
4. **Fast.** Rules are compiled once into Java objects. A request never reads rule text (design doc §10).
5. **Explicit about data.** The compiler knows exactly which counters and profile fields a rule needs, so Prahari keeps only those (FR-19, FR-29).

---

## 2. The rule record

A rule is more than its condition. FR-26 says every rule has an ID, checkpoint, condition, action, mode and description. This section defines each one.

### 2.1 Example

In this document, tests and examples, rules are written as YAML. The admin API ([05 API spec](05-api-spec.md)) uses the same field names in JSON.

```yaml
id: ATO_NEW_DEVICE_BIG_AMOUNT
checkpoint: PAYMENT
condition: |
  device.is_new
    && txn.amount > 10000      # rupees; the compiler converts to paise
action: CHALLENGE
mode: LIVE
description: >
  A payment over ₹10,000 from a device that is new for this user.
  Common first step of an account takeover.

# Optional (FR-36). Set through their own endpoint.
rolloutPercent: 10
segment: txn.merchant_category == "P2P"
```

(`|` in YAML means "keep the line breaks", so line numbers in error messages match what you wrote. `>` means "fold lines into one paragraph".)

### 2.2 Fields written by the analyst

| Field | Required | Type | Rules | Version |
|---|---|---|---|---|
| `id` | Yes | text | Uppercase letters, digits and `_`. Starts with a letter. 3 to 64 characters. Pattern: `^[A-Z][A-Z0-9_]{2,63}$`. Unique. Can't be changed after creation. Must not start with `FALLBACK_` (reserved for fallback reason codes, FR-8, FR-9). The ID is the **reason code** returned with decisions (FR-2), so make it meaningful. | V1 |
| `checkpoint` | Yes | `PAYMENT` or `ADD_PAYEE` | Which moment the rule runs at. One rule, one checkpoint. Can't be changed after creation (make a new rule instead). | V1 |
| `condition` | Yes | rule-language text | The expression this document defines. Must have type Boolean (true/false). At most 4,000 characters (§11). | V1 |
| `action` | Yes | `CHALLENGE`, `REVIEW` or `BLOCK` | What happens when the condition is true. `ALLOW` is not allowed as a rule action (see §12.1). | V1 |
| `mode` | Yes | `DRAFT`, `SHADOW`, `LIVE`, `DISABLED` | Only `SHADOW` and `LIVE` rules run (FR-31). New rules start as `DRAFT`. Mode is changed through the admin API, not by editing the rule. | V1 |
| `description` | Yes | text | 1 to 500 characters. What the rule catches, in plain English, for whoever is on call later. | V1 |
| `rolloutPercent` | No | integer 0 to 100 | Only matters when `mode` is `LIVE`. The rule is live for this percentage of users, chosen stably by `hash(ruleId, userId) mod 100 < rolloutPercent` (design doc §14.1). For other users it runs as shadow. Default 100. | **V2** |
| `segment` | No | rule-language text | A Boolean condition that limits the rule to part of the traffic, for example one merchant category. May use **request fields only** (`txn.*`, `device.is_new`, `payee.is_new`): no counters, no profile fields. If the segment is false, the rule is skipped completely for that request. Default: no segment (all traffic). | **V2** |

### 2.3 Fields filled in by the server

These appear in API responses. You never write them.

| Field | Meaning |
|---|---|
| `version` | Starts at 1. Every edit creates a new version; old versions are kept (FR-32). |
| `createdAt`, `createdBy` | When and by whom (the API key's name) this version was made. |
| `source` | `HUMAN`, or `ASSISTANT` for rules drafted by the V2 LLM assistant (FR-58). |
| `featurePlan` | The counters and profile fields this rule needs, worked out by the compiler (§9.5). |

---

## 3. A quick tour of conditions

Before the formal grammar, here is the whole language by example.

```
txn.amount > 10000                       # amount over ₹10,000
device.is_new                            # a true/false fact on its own is a condition
!payee.is_new                            # "not": the payee is NOT new
count(user, 1h) >= 5                     # 5 or more payments by this user in the last hour
sum(user, 24h) + txn.amount > 50000      # total including this payment is over ₹50,000
distinct_payers(payee, 1h) > 20          # more than 20 different people paid this payee in the last hour
pair_count(user, payee, 24h) == 0        # first payment from this user to this payee today
txn.amount > 1.5 * profile.user.max_amount_30d   # 50% above the user's biggest payment this month
txn.merchant_category in ["P2P", "WALLET"]       # one of these categories
count(user, 24h, ADD_PAYEE) >= 3         # added 3+ payees in the last 24 hours (read at a PAYMENT)
(a || b) && c                            # parentheses group things as usual
```

Three things to remember:

1. **Money is written in rupees.** `10000` next to an amount means ₹10,000. Inside, Prahari stores paise (§5.2).
2. **Counters describe the past.** `count(user, 1h)` is the number of earlier requests. It does *not* include the request being decided (FR-17).
3. **`1m` means one minute**, never one month. The only windows are `1m`, `1h` and `24h`.

---

## 4. Grammar

### 4.1 What is EBNF?

**EBNF** (Extended Backus–Naur Form) is a standard way to write down exactly which texts are valid in a language. Read it like this:

| Notation | Meaning |
|---|---|
| `a = b ;` | "an `a` is made of a `b`" |
| `"text"` | that exact text |
| `a , b` | `a` followed by `b` |
| `a \| b` | `a` or `b` |
| `[ a ]` | `a` is optional (zero or one) |
| `{ a }` | `a` repeated zero or more times |
| `( a )` | grouping |
| `(* ... *)` | a comment |

### 4.2 The grammar

The grammar is the same in V1 and V2. **V2 adds new names (functions and fields), not new syntax.**

```ebnf
(* ===== Structure (one rule per level of precedence, lowest first) ===== *)
condition      = expression ;
expression     = or_expr ;
or_expr        = and_expr , { "||" , and_expr } ;
and_expr       = comparison , { "&&" , comparison } ;
comparison     = additive , [ ( compare_op , additive ) | ( "in" , list ) ] ;
compare_op     = "==" | "!=" | "<" | "<=" | ">" | ">=" ;
additive       = multiplicative , { ( "+" | "-" ) , multiplicative } ;
multiplicative = unary , { ( "*" | "/" ) , unary } ;
unary          = ( "!" | "-" ) , unary
               | primary ;
primary        = literal
               | call
               | field
               | "(" , expression , ")" ;

(* ===== Pieces ===== *)
field          = identifier , "." , identifier , { "." , identifier } ;
call           = identifier , "(" , argument , { "," , argument } , ")" ;
argument       = identifier | duration ;          (* entity names and checkpoints are identifiers *)
list           = "[" , list_item , { "," , list_item } , "]" ;
list_item      = [ "-" ] , ( integer | decimal ) | string ;
literal        = integer | decimal | string | "true" | "false" ;

(* ===== Tokens (the "words" the lexer produces) ===== *)
identifier     = letter , { letter | digit | "_" } ;
integer        = digit , { [ "_" ] , digit } ;     (* 10_000 is allowed; "_" only between digits *)
decimal        = integer , "." , digit , { digit } ;
duration       = digit , { digit } , ( "s" | "m" | "h" | "d" ) ;
                 (* the lexer accepts any of these so it can give a clear error;
                    only 1m, 1h and 24h pass the type check (§7.4) *)
string         = '"' , { string_char } , '"' ;
string_char    = any character except '"', '\' or a line break
               | '\"' | '\\' ;
letter         = "a" .. "z" | "A" .. "Z" ;
digit          = "0" .. "9" ;

(* ===== Ignored between tokens ===== *)
whitespace     = " " | tab | line break ;
comment        = "#" , { any character except a line break } ;
```

### 4.3 Notes on the grammar

- **Comparisons can't be chained.** `comparison` allows at most one comparison operator, so `1 < x < 5` is a syntax error. Write `1 < x && x < 5`. This avoids a classic trap where `1 < x < 5` silently means `(1 < x) < 5`.
- **`!` binds tightly**, like in Java. `!device.is_new && payee.is_new` means `(!device.is_new) && payee.is_new`. To negate an `in` test, use parentheses: `!(txn.merchant_category in ["P2P"])`.
- **Telling calls, fields and bare names apart.** After an identifier, the parser looks at the next token: `(` means a function call, `.` means a field, anything else is an error ("a name on its own is not a value"). The only bare names allowed are inside call arguments (`user`, `PAYMENT`) and the keywords `true`, `false` and `in`.
- **Keywords and names are case-sensitive.** `True`, `COUNT` and `Txn.amount` are all errors.
- **Strings** use double quotes. The only escapes are `\"` and `\\`. At most 256 characters. Comparisons are exact and case-sensitive.
- **Comments** start with `#` and run to the end of the line. They are allowed anywhere whitespace is.
- **Line and column** are counted from the start of the `condition` text: the first character is line 1, column 1. A tab counts as one column.

---

## 5. Types

Every expression has a **type**. The compiler works out all types before a rule is accepted, so a type mistake is a save-time error, never a runtime surprise (FR-28).

### 5.1 The types

| Type | What it holds | Stored as | Examples |
|---|---|---|---|
| **Money** | An amount of money | 64-bit integer (`long`) number of **paise** (₹1 = 100 paise) | `txn.amount`, `sum(user, 24h)`, `profile.user.avg_amount_30d` |
| **Integer** | A whole number | 64-bit integer (`long`) | `count(user, 1h)`, `profile.user.account_age_days` |
| **Boolean** | true or false | `boolean` | `device.is_new`, `true`, `count(user, 1h) > 3` |
| **String** | Text | Java `String` (only compared, never built) | `txn.merchant_category`, `"P2P"` |
| **Duration** | A counter window | One of three fixed values | `1m`, `1h`, `24h` |

Two more things exist only inside the compiler:

- **Number literal (untyped):** a number you typed, like `10000` or `1.5`, before the compiler decides whether it means Money or Integer (§5.3).
- **Factor:** a decimal literal used as a multiplier, like the `1.5` in `1.5 * profile.user.avg_amount_30d` (§5.4). A factor can't be stored, compared or used on its own.

**Duration** values can only appear as function arguments. `1h > 5` is an error.

### 5.2 Money: rupees in, paise inside

Money is the one type where a mistake costs real money, so the rules are strict ([ADR-011](adr/ADR-011-money-as-paise.md)):

- **Inside Prahari, money is always a whole number of paise in a `long`.** There is no `float` or `double` anywhere money is involved.
- **Rule authors write rupees**, because that is how analysts think. `txn.amount > 10000` means "more than ₹10,000".
- **The compiler converts** a rupee literal to paise once, at compile time, using exact decimal arithmetic: `10000` becomes `1_000_000` paise; `99.50` becomes `9_950` paise.
- **A money literal may have at most 2 digits after the decimal point** (1 paisa is the smallest unit). `99.505` is an error.
- Money **fields and counters are already in paise** (for example, the decision API sends `amount_paise`). They are not converted again.

### 5.3 How a number literal gets its type

A number literal takes its type from what it sits next to:

| Where the literal appears | It becomes | Example |
|---|---|---|
| In `+`, `-`, a comparison, or an `in` list, next to a **Money** value | **Money** (rupees → paise) | `txn.amount > 10000` → compares with 1,000,000 paise |
| In `+`, `-`, a comparison, or an `in` list, next to an **Integer** value | **Integer** (must be a whole number) | `count(user, 1h) >= 5` |
| As one side of `*`, as a whole number | **Integer** multiplier | `3 * profile.user.avg_amount_30d` |
| As one side of `*`, with a decimal point | **Factor** | `1.5 * profile.user.avg_amount_30d` |
| As the right side of `/` | **Integer** divisor (must be whole) | `sum(user, 24h) / 2` |
| Next to another literal only | Integer if whole, else an error | `5 > 3` (allowed, with a "constant condition" warning) |

So `count(user, 1h) > 2.5` is an error ("Integer values are whole numbers"), and `txn.amount * 1.5` is fine.

### 5.4 Decimal factors: exactly how they're computed

Analysts often want "50% above normal": `txn.amount > 1.5 * profile.user.avg_amount_30d`. That needs a fraction, but money must stay in whole paise with no floating point. Here is the exact recipe.

1. **At compile time**, a factor literal is stored as a whole number scaled by 10,000. `1.5` becomes `15_000`. `0.25` becomes `2_500`. A factor may have **at most 4 digits after the decimal point**. `1.23456` is an error.
2. **At run time**, `factor × value` is computed as:

   ```
   product = value × scaledFactor          (exact 64-bit multiply; overflow → see §8.3)
   result  = product ÷ 10,000, rounded to the nearest whole number,
             with exact halves rounded away from zero
   ```

3. **The result has the type of the value**: Money stays Money (in paise), Integer stays Integer.

**Worked example.** `profile.user.avg_amount_30d` is ₹1,234.57 = `123_457` paise.

```
123_457 × 15_000 = 1_851_855_000
1_851_855_000 ÷ 10_000 = 185_185.5  → exactly half → round away from zero → 185_186 paise (₹1,851.86)
```

The rule then compares `txn.amount` (in paise) with `185_186`. Same inputs always give the same answer on every machine, which replay needs (NFR-4).

**One rounding rule for the whole language.** Every operation that could produce a fraction (factor multiply, and `/`) rounds to the nearest whole paisa or whole number, with exact halves rounded away from zero. Note that this differs from Java: in a Prahari rule `7 / 2` is `4`, not `3`. `-7 / 2` is `-4`.

### 5.5 What each operator accepts

| Expression | Left side | Right side | Result |
|---|---|---|---|
| `a + b`, `a - b` | Money | Money | Money |
| | Integer | Integer | Integer |
| `a * b` | Integer | Integer | Integer |
| | Money | Integer (either order) | Money |
| | Money | Factor (either order) | Money, rounded (§5.4) |
| | Integer | Factor (either order) | Integer, rounded (§5.4) |
| `a / b` | Integer | Integer | Integer, rounded |
| | Money | Integer | Money, rounded |
| `-a` | Money or Integer | — | same type |
| `a == b`, `a != b` | any type except Duration | same type | Boolean |
| `a < b`, `<=`, `>`, `>=` | Money | Money | Boolean |
| | Integer | Integer | Boolean |
| `a in [list]` | Money, Integer or String | list items of that type | Boolean |
| `!a` | Boolean | — | Boolean |
| `a && b`, `a \|\| b` | Boolean | Boolean | Boolean |

Anything not in this table is a type error.

### 5.6 Type errors

The compiler rejects all of these (FR-28). §10 shows the exact messages.

| # | Mistake | Example |
|---|---|---|
| TE-1 | The whole condition isn't Boolean | `txn.amount + 500` |
| TE-2 | Comparing two different types | `txn.amount > count(user, 1h)` (Money vs Integer), `device.is_new == 1` |
| TE-3 | Ordering (`<`, `>`, …) on String or Boolean | `txn.merchant_category > "A"` |
| TE-4 | Arithmetic on Boolean or String (there is no string joining) | `txn.merchant_category + "X"` |
| TE-5 | Adding or subtracting Money and an Integer value | `sum(user, 1h) + count(user, 1h)` |
| TE-6 | Multiplying Money by Money | `txn.amount * profile.user.avg_amount_30d` |
| TE-7 | Dividing by Money, or by a decimal | `txn.amount / profile.user.avg_amount_30d`, `txn.amount / 1.5` |
| TE-8 | A decimal where a whole number is needed | `count(user, 1h) > 2.5` |
| TE-9 | Too many decimal places | `txn.amount > 99.505` (money: max 2), `1.23456 * txn.amount` (factor: max 4) |
| TE-10 | `!`, `&&` or `\|\|` on a non-Boolean | `!txn.amount` |
| TE-11 | `in` list items of the wrong or mixed types, or `in` on a Boolean | `txn.merchant_category in ["P2P", 5]` |
| TE-12 | A Duration outside a function argument | `1h > 5` |
| TE-13 | Wrong function arguments (entity, window, checkpoint, or how many) | `distinct_payers(user, 1h)`, `count(user)` |
| TE-14 | Unknown name, or a name that isn't available here (wrong checkpoint) | `txn.amout`, `txn.amount` in an `ADD_PAYEE` rule |
| TE-15 | A constant that can't be computed (literal overflow, literal division by zero) | `txn.amount > 99999999999999999999`, `count(user, 1h) / 0 > 1` |

---

## 6. Operators

### 6.1 Precedence

**Precedence** decides which operator applies first when there are no parentheses, just as `2 + 3 × 4` is 14 in school maths. Higher rows bind tighter.

| Level | Operators | Meaning | Grouping |
|---|---|---|---|
| 1 (tightest) | `( )`, `.`, `f(...)` | parentheses, field access, function call | — |
| 2 | `!`, unary `-` | not, negative | right to left (`!!a` is `!(!a)`) |
| 3 | `*`, `/` | multiply, divide | left to right |
| 4 | `+`, `-` | add, subtract | left to right |
| 5 | `==`, `!=`, `<`, `<=`, `>`, `>=`, `in` | compare | **not chainable** (§4.3) |
| 6 | `&&` | and | left to right |
| 7 (loosest) | `\|\|` | or | left to right |

So `a || b && c` means `a || (b && c)`. When mixing `&&` and `||`, add parentheses anyway: the next reader will thank you.

### 6.2 Short-circuit evaluation

`&&` and `||` evaluate the left side first, and skip the right side when the answer is already known:

- `a && b`: if `a` is false, `b` is not evaluated.
- `a || b`: if `a` is true, `b` is not evaluated.

**What short-circuit does *not* change:** counters. All counter values a rule set needs are gathered from the shards *before* any rule runs (design doc §3, steps 5–7). Skipping `b` saves a little CPU but never skips a counter update, so counters stay correct and replay stays exact.

**What it *does* change:** it can prevent a runtime error. Put the guard first:

```
count(device, 1h) >= 30 && sum(device, 1h) / count(device, 1h) < 50
```

If the count is 0, the left side is false, so the division never runs.

### 6.3 `in` lists

`x in [a, b, c]` is true if `x` equals any item. Items must be literals of the same type as `x`. Money items are rupees (`txn.amount in [1, 2, 5]` means ₹1, ₹2 or ₹5). A list has 1 to 100 items. The compiler turns the list into a hash set, so checking is one lookup no matter how long the list is.

---

## 7. Facts: fields and counter functions

A **fact** (or **feature**) is one piece of information a rule looks at (see [glossary](glossary.md)). There are three kinds.

### 7.1 Request fields

Taken straight from the decision request ([05 API spec](05-api-spec.md)).

| Field | Type | Checkpoints | Meaning | Version |
|---|---|---|---|---|
| `txn.amount` | Money | `PAYMENT` only | The payment amount (from `amount_paise`). | V1 |
| `txn.merchant_category` | String | `PAYMENT` only | The category the caller sent, for example `"P2P"`. Empty string `""` if not sent. | V1 |
| `device.is_new` | Boolean | both | The caller says this device is new for this user: first used less than 24 hours ago. | V1 |
| `payee.is_new` | Boolean | both | The caller says this user has never paid this payee before. Adding a payee doesn't count, so the first payment after an `ADD_PAYEE` is still to a new payee. | V1 |

Using `txn.amount` or `txn.merchant_category` in an `ADD_PAYEE` rule is a compile error: adding a payee has no amount.

### 7.2 Profile fields

**Profiles** are slow-changing facts loaded from Postgres, refreshed nightly (FR-22). Each decision uses one profile version (FR-23, FR-24).

| Field | Type | Meaning | Default if missing (FR-25) |
|---|---|---|---|
| `profile.user.exists` | Boolean | A profile was found for this user. | `false` |
| `profile.user.account_age_days` | Integer | Days since the user's account was created. | `0` |
| `profile.user.txn_count_30d` | Integer | Number of payments in the last 30 days. | `0` |
| `profile.user.avg_amount_30d` | Money | Average payment amount in the last 30 days. `0` when `txn_count_30d` is 0. | `0` |
| `profile.user.max_amount_30d` | Money | Biggest single payment in the last 30 days. | `0` |
| `profile.payee.exists` | Boolean | A profile was found for this payee. | `false` |
| `profile.payee.account_age_days` | Integer | Days since the payee's account was created. | `0` |
| `profile.payee.distinct_payers_30d` | Integer | Number of different people who paid this payee in the last 30 days. | `0` |
| `profile.payee.is_merchant` | Boolean | The payee is a registered merchant, not a person. | `false` |

All profile fields are V1. Exact column names live in [06 Data and storage](06-data-and-storage.md).

**Missing profiles are normal, not errors.** A user who signed up today has no profile until tonight's refresh. The rule sees the defaults above. Defaults are chosen to mean "brand new": age 0, no history.

**Watch out for the default trap.** `txn.amount > 1.5 * profile.user.max_amount_30d` is true for *every* payment by a user with no history, because `1.5 × 0 = 0`. Guard such rules with a history check: `profile.user.txn_count_30d >= 5 && ...`. The examples in §13 do this.

**Blocklist fields.** Two more facts that Prahari knows by itself, not from the caller (FR-54):

| Field | Type | Checkpoints | Meaning | Version |
|---|---|---|---|---|
| `device.blocklisted` | Boolean | both | This device was used in a confirmed fraud: a `FRAUD_CONFIRMED` outcome put it on the blocklist ([05 API spec](05-api-spec.md) §4), and nobody has removed it. | V2 |
| `payee.blocklisted` | Boolean | both | This payee received the money of a confirmed fraud. | V2 |

### 7.3 Counter functions

**Counters** are running tallies over a recent time window, kept in memory in the shards (design doc §7).

| Function | Returns | Entities allowed | Checkpoints allowed | Meaning | Version |
|---|---|---|---|---|---|
| `count(e, w)` | Integer | `user`, `device`, `payee` | both | Number of earlier requests by this entity in window `w`. | V1 |
| `sum(e, w)` | Money | `user`, `device`, `payee` | `PAYMENT` only | Total amount of earlier payment attempts in `w`. | V1 |
| `distinct_payers(payee, w)` | Integer | `payee` only | both | Number of *different* users who sent earlier requests to this payee in `w`. If the counter is saturated, returns the cap (10,000). | V1 |
| `saturated(payee, w)` | Boolean | `payee` only | both | True if `distinct_payers(payee, w)` hit its cap of 10,000 different values (FR-21). Shares the same counter. | V1 |
| `pair_count(user, payee, w)` | Integer | exactly `user, payee` | both | Number of earlier requests from this user to this payee in `w`. | V1 |
| `pair_sum(user, payee, w)` | Money | exactly `user, payee` | `PAYMENT` only | Total amount from this user to this payee in `w`. | V1 |
| `success_sum(e, w)` | Money | `user`, `device`, `payee` | none, but rules of both may use it | Total amount of payments that succeeded in `w` (outcome `SUCCESS`, FR-53). | V2 |
| `failed_count(e, w)` | Integer | `user`, `device`, `payee` | none, but rules of both may use it | Number of payments that failed in `w` (outcome `FAILED`, FR-53). | V2 |
| `chargeback_count(e, w)` | Integer | `user`, `device`, `payee` | none, but rules of both may use it | Number of payments that were taken back in `w` (outcome `CHARGEBACK`, FR-53). | V2 |

**Which entity is which?** `user` is the request's `user_id` (the payer), `device` is its `device_id`, and `payee` is its `payee_id`. At `ADD_PAYEE`, `payee` is the payee being added.

**Counters count attempts.** Every request at a checkpoint is counted, including ones that were blocked or fell back (FR-18, [ADR-006](adr/ADR-006-attempt-counters.md)).

**Counters describe history before this request (FR-17).** If a user has made 4 payments in the last hour, `count(user, 1h)` is `4` while deciding the 5th. After the decision, the 5th is added. So "block the 6th payee added in an hour" is `count(user, 1h) >= 5`.

**Counters of outcomes count results.** `success_sum`, `failed_count` and `chargeback_count` hear from the outcome feed ([05 API spec](05-api-spec.md) §4) what became of earlier payments. Three things to know:

- **They know only what they were told so far.** A payment of one second ago is in `count(user, 1h)` already, but its result may still be on the way. Use them next to the counters of attempts, not instead of them.
- **The time is when it happened,** not when Prahari heard of it (FR-55). A chargeback of three hours ago that arrives now is in the 24-hour window, but not in the 1-hour window.
- **They take no checkpoint argument,** because an outcome belongs to no checkpoint. Without a feed they are always 0.

**The optional checkpoint argument.** `count`, `sum`, `distinct_payers`, `saturated`, `pair_count` and `pair_sum` take an optional third (or fourth, for pair functions) argument: `PAYMENT` or `ADD_PAYEE`.

- Without it, the counter counts events at the **rule's own checkpoint**. In a `PAYMENT` rule, `count(user, 1h)` counts payments.
- With it, the rule can read a counter from the **other** checkpoint. In a `PAYMENT` rule, `count(user, 24h, ADD_PAYEE)` counts payees added in the last 24 hours. This is how the payee-add spree rule (§13.4) works.
- `sum` and `pair_sum` with `ADD_PAYEE` are errors: `ADD_PAYEE` requests have no amount.

### 7.4 Windows

| Window | Written | Bucket size | Precision |
|---|---|---|---|
| Last 1 minute | `1m` | 5 s | ±5 s |
| Last 1 hour | `1h` | 5 min | ±5 min |
| Last 24 hours | `24h` | 2 h | ±2 h |

These are the **only** windows (FR-16). Each one is a ring of 12 buckets ([ADR-010](adr/ADR-010-twelve-bucket-windows.md)). `30m`, `2h` and `7d` are compile errors. Why so strict? Every distinct window costs memory for every key, and a fixed set keeps memory predictable (NFR-6).

"Precision ±5 min" means `count(user, 1h)` may include events from up to 1 hour 5 minutes ago, because whole buckets are added together. Write thresholds with that slack in mind.

---

## 8. Edge cases

### 8.1 Missing values

The language has **no null**. Every fact always has a value:

| Fact kind | When "missing" | Value used |
|---|---|---|
| Request String (`txn.merchant_category`) | Caller didn't send it | `""` |
| Request Boolean (`device.is_new`, …) | Caller didn't send it | `false` (the protobuf default) |
| Profile field | No profile for this user or payee | The defaults in §7.2 (FR-25) |
| Counter | Key never seen, or evicted after 24 h of no activity (FR-20) | `0` (and `saturated` is `false`) |
| Counter that just became needed | New rule set needs a counter that wasn't kept before | Starts at `0` at publish time ("cold start"; design doc §10). The publish response warns. A backfill can fill it from the journal (design doc §14.4). |

If the deadline passes before counters arrive, rules don't run at all: the fallback decision is used instead (FR-7, FR-8). So rules never see half-gathered facts.

### 8.2 Integer overflow

Money and Integer are 64-bit signed `long`s. Their largest value is about 9.2 × 10¹⁸, which is ₹9.2 × 10¹⁶ in paise: far beyond any real total. Still, the language defines what happens:

- **At compile time:** a literal that doesn't fit in a `long` after converting to paise is an error (TE-15). Constant parts are computed at compile time with the same checks.
- **At run time:** every `+`, `-`, `*` and factor multiply uses exact arithmetic (Java's `Math.addExact`, `Math.multiplyExact` and friends). If a result would overflow, the rule's result is **ERROR** (§8.4). It never silently wraps around to a negative number.

### 8.3 Division by zero

- **Literal zero divisor** (`x / 0`): compile error (TE-15).
- **A divisor that turns out to be zero at run time** (for example `count(user, 1h)` is 0): the rule's result is **ERROR** (§8.4).
- **Best practice:** avoid division. Write `txn.amount > 3 * profile.user.avg_amount_30d` instead of `txn.amount / profile.user.avg_amount_30d > 3` (which is a type error anyway). When you must divide, guard first, as in §6.2.

### 8.4 What ERROR means

A rule evaluates to one of three results: **MATCH**, **NO_MATCH** or **ERROR**. ERROR happens only on run-time overflow or division by zero.

- ERROR counts as **no match**. One broken rule must not block every payment. The time limit and fallback (FR-7, FR-8) are the system-wide safety net; a single rule failing "open" is acceptable.
- The rule ID is recorded in the decision's journal record as an errored rule, and counted in a metric (see [11 Observability](11-observability.md)), so someone notices.
- ERROR is deterministic: the same facts give the same ERROR on replay (NFR-4).
- Implementation note: the evaluator signals ERROR with one pre-allocated exception (no stack trace), caught per rule. Nothing is allocated on this path.

---

## 9. How the compiler works

The compiler turns rule text into a ready-to-run Java object, once, when a rule is saved, validated or published. It lives in `prahari-core` and depends on no framework. It is hand-written, not generated by a parser-generator tool, because the language is small and hand-written code gives the best error messages.

```mermaid
flowchart LR
    T[Rule text] --> L[1. Lexer<br/>text → tokens]
    L --> P[2. Parser<br/>tokens → syntax tree]
    P --> C[3. Type checker<br/>names, types, limits]
    C --> G[4. Code generator<br/>tree → lambda tree]
    C --> F[5. Feature plan<br/>counters + profile fields]
    G --> R[Compiled rule]
    F --> R
```

### 9.1 Stage 1: lexer

The **lexer** reads characters and groups them into **tokens**, the words of the language: `txn`, `.`, `amount`, `>`, `10000`. Each token remembers its line and column. Whitespace and `#` comments are thrown away here. Errors at this stage: unknown characters (`@`), unclosed strings, malformed numbers (`1__0`).

### 9.2 Stage 2: parser

The **parser** checks the tokens follow the grammar and builds a **syntax tree**: a tree of objects that mirrors the structure of the expression.

It is a **recursive-descent parser**: one Java method per grammar rule in §4.2 (`parseOr`, `parseAnd`, `parseComparison`, `parseAdditive`, …). Each method calls the method for the next-tighter level. That's how precedence falls out naturally. For example, `parseAnd` calls `parseComparison` for each side, so comparisons are grouped before `&&` is.

`device.is_new && txn.amount > 10000` becomes:

```
          &&
        /    \
 device.is_new   >
               /   \
       txn.amount   10000
```

The tree uses Java records and a sealed interface (`sealed interface Node permits Binary, Unary, Field, Call, Literal, ...`), so the type checker can use pattern matching and the Java compiler checks every node kind is handled.

The parser stops at the **first** syntax error: after a syntax error, later messages are usually noise. It also tracks nesting depth and stops with an error past the limit in §11, so a hostile input can't overflow the Java stack.

### 9.3 Stage 3: type checker

The **type checker** walks the tree and:

1. **Resolves names** against the feature catalog (§14): is `txn.amout` real? Is this field available at this checkpoint? Unknown names get a "did you mean" suggestion when a real name is within 2 typing edits.
2. **Checks function arguments:** right entity, allowed window, allowed checkpoint, right number of arguments.
3. **Gives every node a type** using the tables in §5, and converts number literals to Money (paise), Integer or Factor (§5.3, §5.4).
4. **Computes constant parts** (like `2 * 3`) with overflow checks, and rejects literal division by zero.
5. **Checks limits** (§11).

Unlike the parser, the type checker keeps going after an error and reports **all** type errors it finds (up to 20), so an analyst can fix several at once.

### 9.4 Stage 4: code generator (the lambda tree)

The checked tree is turned into a **tree of small Java lambda objects**. A lambda here is a tiny object with one method, like `f -> f.getLong(3) > 1_000_000L`. Each node becomes one lambda that calls its children's lambdas.

```java
// What the compiler builds for:  device.is_new && txn.amount > 10000
interface LongNode { long eval(Facts f); }
interface BoolNode { boolean eval(Facts f); }

LongNode amount   = f -> f.getLong(SLOT_TXN_AMOUNT);    // slot numbers come from the feature plan
LongNode limit    = f -> 1_000_000L;                     // ₹10,000 converted to paise at compile time
BoolNode isNew    = f -> f.getBool(SLOT_DEVICE_IS_NEW);
BoolNode bigEnough = f -> amount.eval(f) > limit.eval(f);
BoolNode rule     = f -> isNew.eval(f) && bigEnough.eval(f);   // Java's && short-circuits for us
```

`Facts` is a flat holder of all gathered values for one request: a `long[]` for numbers and booleans (0/1), and a small `String[]` for text. Each fact has a fixed **slot** number, assigned when the rule set is built. Reading a fact is an array lookup: no map lookup, no string, no allocation.

Why lambdas and not something else (design doc §10, [ADR-004](adr/ADR-004-own-rule-language.md))?

- **Not re-reading text per request:** parsing on every request would be slow.
- **Not generating bytecode:** faster in theory, but much harder to write, debug and explain. The JIT (Java's just-in-time compiler) already optimises small lambda trees well. If the benchmark ever shows rule evaluation is the bottleneck, bytecode generation can be revisited in an ADR.

### 9.5 Stage 5: the feature plan (FR-29)

While type checking, the compiler records every fact the rule reads:

- each **counter** as `(function family, entity, window, checkpoint)`, for example `(COUNT, device, 1h, PAYMENT)`. `distinct_payers` and `saturated` on the same payee, window and checkpoint are the **same** counter;
- each **profile field**, for example `profile.user.max_amount_30d`;
- each **request field**.

This per-rule list is the rule's `featurePlan`, returned by the validate API.

**At publish time**, the plans of all `SHADOW` and `LIVE` rules are merged into the rule set's plan, per checkpoint. There is one subtle part. For a request at checkpoint C, the plan has two lists:

- **read:** counters needed by rules *at C*;
- **add:** counters *of checkpoint C* that *any* active rule reads, at any checkpoint.

Why both? Example rule set:

```
ADD_PAYEE_SPREE         (ADD_PAYEE):  count(user, 1h) >= 5
SPREE_THEN_BIG_PAYMENT  (PAYMENT):    count(user, 24h, ADD_PAYEE) >= 3 && ...
```

The merged plan is:

```
checkpoint PAYMENT
  read : count(user, 24h) at ADD_PAYEE, ...
  add  : (counters of PAYMENT that some rule reads)
checkpoint ADD_PAYEE
  read : count(user, 1h) at ADD_PAYEE
  add  : count(user, 1h) at ADD_PAYEE,
         count(user, 24h) at ADD_PAYEE      ← no ADD_PAYEE rule reads this,
                                              but a PAYMENT rule does, so ADD_PAYEE requests must feed it
```

Without the "add" list, the 24-hour `ADD_PAYEE` counter would never grow, and the payment rule would silently never fire.

The shard message for one key carries both lists, so "read these, then add to those" is still one atomic step per key (design doc §7). Counters no rule needs are not kept at all (FR-19).

---

## 10. Error messages

### 10.1 Format

Every compile error has the same shape (FR-27):

```
<ruleId>:<line>:<column>: error: <message>
  <line> | <the source line>
         | <spaces>^^^^      ← points at the problem
```

When there is no rule ID yet (for example on the validate endpoint without an ID), `<rule>` is used. Warnings use the same format with `warning:`. The admin API returns the same information as JSON fields (`line`, `column`, `message`); see [05 API spec](05-api-spec.md).

Errors in the rule record itself (bad ID, unknown action) aren't in the condition, so they name the field instead: `ATO_X: field 'action': must be one of CHALLENGE, REVIEW, BLOCK`.

### 10.2 Examples

Each example shows the condition, then the exact error text.

**E1. Missing value after an operator (syntax).** Condition: `txn.amount >`

```
ATO_X:1:13: error: expected a value after '>', but the condition ended
  1 | txn.amount >
    |             ^
```

**E2. Typo in a field name.** Condition: `txn.amout > 10000`

```
ATO_X:1:1: error: unknown field 'txn.amout'. Did you mean 'txn.amount'?
  1 | txn.amout > 10000
    | ^^^^^^^^^
```

**E3. Comparing a Boolean with a number (type).** Condition: `device.is_new > 5`

```
ATO_X:1:15: error: operator '>' cannot compare Boolean with a number. '>' needs two Money values or two Integer values
  1 | device.is_new > 5
    |               ^
```

**E4. A window that doesn't exist.** Condition: `count(user, 30m) > 3`

```
CARD_X:1:13: error: window '30m' is not allowed. Use 1m, 1h or 24h
  1 | count(user, 30m) > 3
    |             ^^^
```

**E5. Wrong entity for a function.** Condition: `distinct_payers(user, 1h) > 20`

```
MULE_X:1:17: error: distinct_payers() only accepts the entity 'payee', but found 'user'
  1 | distinct_payers(user, 1h) > 20
    |                 ^^^^
```

**E6. Dividing Money by Money.** Condition: `txn.amount / profile.user.avg_amount_30d > 3`

```
ATO_X:1:12: error: cannot divide Money by Money. Write it as a multiplication instead, for example: txn.amount > 3 * profile.user.avg_amount_30d
  1 | txn.amount / profile.user.avg_amount_30d > 3
    |            ^
```

**E7. Field not available at this checkpoint.** An `ADD_PAYEE` rule with condition: `txn.amount > 5000`

```
SPREE_X:1:1: error: field 'txn.amount' is not available at checkpoint ADD_PAYEE (it exists only for PAYMENT)
  1 | txn.amount > 5000
    | ^^^^^^^^^^
```

**E8. Chained comparison.** Condition: `1 < count(user, 1h) < 5`

```
CARD_X:1:21: error: comparisons cannot be chained. Use '&&' instead, for example: 1 < x && x < 5
  1 | 1 < count(user, 1h) < 5
    |                     ^
```

**E9. Single `=` instead of `==`.** Condition: `txn.merchant_category = "P2P"`

```
SEG_X:1:23: error: unexpected '='. To compare, use '=='
  1 | txn.merchant_category = "P2P"
    |                       ^
```

**E10. Unclosed call on a later line.** Condition (3 lines):

```
device.is_new
  && txn.amount > 10000
  && sum(user, 24h
```

```
ATO_X:3:19: error: expected ')' to close the call to sum() opened at line 3, column 9, but the condition ended
  3 |   && sum(user, 24h
    |                   ^
```

**E11. Too many decimal places in money.** Condition: `txn.amount > 99.505`

```
CARD_X:1:14: error: money value 99.505 has more than 2 digits after the decimal point (1 paisa is the smallest unit)
  1 | txn.amount > 99.505
    |              ^^^^^^
```

**E12. Condition isn't true/false.** Condition: `txn.amount + 500`

```
ATO_X:1:1: error: the condition must be true or false (Boolean), but this expression is Money
  1 | txn.amount + 500
    | ^^^^^^^^^^^^^^^^
```

**E13. Summing at a checkpoint with no amount.** Condition: `sum(user, 24h, ADD_PAYEE) > 0`

```
SPREE_X:1:16: error: sum() cannot use checkpoint ADD_PAYEE, because ADD_PAYEE requests have no amount
  1 | sum(user, 24h, ADD_PAYEE) > 0
    |                ^^^^^^^^^
```

**E14. A checkpoint for a counter of outcomes.** Condition: `success_sum(user, 24h, PAYMENT) > 100000`

```
ATO_X:1:1: error: success_sum() takes 2 arguments (entity, window), but found 3
  1 | success_sum(user, 24h, PAYMENT) > 100000
    | ^^^^^^^^^^^
```

**E15. Rule too big (limit).** A generated condition with 214 nodes:

```
GEN_X:1:1: error: condition is too complex: 214 nodes (the limit is 200). Split it into several rules
```

**W1. Warning, not an error.** Condition: `5 > 3`

```
TEST_X:1:1: warning: condition is always true. Did you mean to compare a field?
  1 | 5 > 3
    | ^^^^^
```

---

## 11. Safety and limits

FR-30 says rule evaluation must have no side effects and can't run arbitrary code. NFR-11 says the rule language can't execute arbitrary code. This is how the language guarantees it **by construction**, not by trying to block bad things afterwards.

### 11.1 What the language cannot do

| Can't | Why that's guaranteed |
|---|---|
| Loop or recurse | The grammar has no loop, no recursion, no way to define a function or rule that calls another. |
| Store anything | No variables, no assignment. The only operators compute a value from their inputs. |
| Change counters | Counters are gathered *before* rules run. Rules receive a read-only `Facts` object. |
| Do I/O (files, network, logs, time) | There is no function for it. The only functions are the fixed list in §7.3, all reading from `Facts`. |
| Touch Java objects or classes | Names are resolved only against the feature catalog. There is no reflection, no method calls on objects, no `new`. Compare SpEL or MVEL, where an expression can call Java methods unless carefully locked down ([ADR-004](adr/ADR-004-own-rule-language.md)). |
| Build strings or allocate memory | No string joining; `in` lists become sets at compile time. Evaluation allocates nothing. |
| Depend on when it runs | No "now", no random. The same facts always give the same result (NFR-4). |

### 11.2 Bounded cost

Every node does a fixed, small amount of work (an array read, an arithmetic step, or one hash-set lookup for `in`). So the cost of evaluating a rule is at most proportional to its node count, and the limits below cap the node count. There is no input that makes a rule slow.

| Limit | Value | Why |
|---|---|---|
| Condition length | 4,000 characters | Keeps rules human-sized. |
| Syntax-tree nodes per condition | 200 | Caps evaluation cost per rule. |
| Nesting depth | 32 | Prevents a stack overflow in the parser and evaluator. |
| Items in one `in` list | 100 | Nobody can review a longer one. Devices and payees of confirmed frauds have the blocklist. |
| String literal length | 256 characters | Same reason. |
| Counter references per rule | 16 | Caps shard work a single rule can cause. |
| `SHADOW` + `LIVE` rules per rule set | 500 | Caps total evaluation time per request. |
| Distinct counters per rule set | 64 | Caps shard work and memory per key (NFR-6). |

With 500 rules of 200 nodes, the worst case is 100,000 node steps per request. Real rule sets are far smaller; the [benchmark plan](09-benchmark-plan.md) measures evaluation time with realistic and worst-case rule sets.

---

## 12. From matches to a decision

### 12.1 Combining actions (FR-3)

All rules at the request's checkpoint run. Then:

1. Take the `LIVE` rules that returned MATCH.
2. If none matched, the decision is `ALLOW` with an empty reason list (FR-2).
3. Otherwise the **strictest action wins**: `BLOCK` > `REVIEW` > `CHALLENGE` > `ALLOW`.

Because the strictest action always wins, a rule with action `ALLOW` could never change a decision. It would only add a confusing reason code. So `ALLOW` isn't a valid rule action. (Allow-listing trusted users needs "override" logic, which FR-3 doesn't have; it's out of scope.)

### 12.2 Reason codes (FR-2)

- The reason codes are the IDs of **all** `LIVE` rules that matched, not only the strictest one. An analyst sees every reason.
- Order: strictest action first, then rule ID in alphabetical order. The order is fixed so the same facts always produce exactly the same response (NFR-4).
- Fallback decisions use the reserved codes `FALLBACK_TIMEOUT` (FR-8) and `FALLBACK_OVERLOAD` (FR-9). No rule ID can start with `FALLBACK_`.

**Example.** Three live rules match: `ATO_NEW_DEVICE_BIG_AMOUNT` (CHALLENGE), `MULE_MANY_PAYERS` (REVIEW), `ATO_FAR_ABOVE_NORMAL` (REVIEW).
Decision: `REVIEW`. Reasons: `["ATO_FAR_ABOVE_NORMAL", "MULE_MANY_PAYERS", "ATO_NEW_DEVICE_BIG_AMOUNT"]`.

### 12.3 Shadow vs live (FR-6)

| Mode | Runs? | Affects the decision? | Recorded? |
|---|---|---|---|
| `DRAFT` | No (only compiled when saved or validated) | No | No |
| `SHADOW` | Yes, on every request at its checkpoint | **No** | Yes: in the journal's shadow results and in metrics |
| `LIVE` | Yes | Yes | Yes: as reason codes |
| `DISABLED` | No | No | No |

A shadow rule is compiled, gathers its counters and is evaluated exactly like a live rule. The only difference is where its result goes. That is what makes shadow results an honest preview of going live. Shadow matches never appear in the response's reason codes.

### 12.4 Errored rules

An ERROR (§8.4) is treated as no match, for live and shadow rules alike, and is recorded separately.

### 12.5 Rollout and segments (FR-36)

1. If a rule has a `segment` and it's false for this request, the rule is **skipped**: not live, not shadow. This holds for `SHADOW` rules too, so a rule in shadow mode shows what it will do once it is live.
2. Otherwise a `LIVE` rule counts as **live** if `hash(ruleId, userId) mod 100 < rolloutPercent`.
3. Otherwise, it counts as **shadow** (design doc §14.1), so metrics can compare the two groups.

Because the hash is stable, a user who is "in" at 10% stays in at 50% and 100%.

A segment is compiled like a condition and has the same limits (§11), except that a counter, a profile field or a blocklist field in it is an error. Messages about it name it, for example `MULE_X:segment:1:1: error: a segment can only use fields of the request, not count()`. If a segment fails with an ERROR (§8.4), so does the rule.

---

## 13. Example rules

Each rule is shown with a one-sentence plain-English meaning. Thresholds are starting points; the simulator and back-tests ([10 Simulator spec](10-simulator-spec.md)) are how they get tuned.

### 13.1 Account takeover (PRD §8, scenario 1)

```yaml
id: ATO_NEW_DEVICE_BIG_AMOUNT
checkpoint: PAYMENT
condition: |
  device.is_new && txn.amount > 10000
action: CHALLENGE
mode: LIVE
description: Payment over ₹10,000 from a device that is new for this user.
```

**In plain English:** a big payment from a device the user started using today gets an OTP challenge.

```yaml
id: ATO_NEW_DEVICE_NEW_PAYEE_BURST
checkpoint: PAYMENT
condition: |
  device.is_new
    && payee.is_new
    && count(device, 1h) >= 3
action: BLOCK
mode: SHADOW
description: New device, new payee, and the device already tried 3+ payments this hour.
```

**In plain English:** a brand-new device that has already tried three or more payments in the last hour, and is now paying someone new, is blocked.

```yaml
id: ATO_FAR_ABOVE_NORMAL
checkpoint: PAYMENT
condition: |
  profile.user.txn_count_30d >= 5                         # only users with real history (see §7.2)
    && txn.amount > 1.5 * profile.user.max_amount_30d
    && device.is_new
action: REVIEW
mode: LIVE
description: From a new device, 50% more than the user's biggest payment in 30 days.
```

**In plain English:** for a user with some history, a payment from a new device that is 50% bigger than anything they paid this month goes to a human.

### 13.2 Money mule (PRD §8, scenario 2)

```yaml
id: MULE_MANY_PAYERS
checkpoint: PAYMENT
condition: |
  distinct_payers(payee, 1h) >= 20
    && !saturated(payee, 1h)              # giant merchants saturate; they are not mules (design doc §14.2)
    && !profile.payee.is_merchant
    && profile.payee.account_age_days < 30
action: REVIEW
mode: LIVE
description: A young, non-merchant payee paid by 20+ different people in an hour.
```

**In plain English:** a personal account under a month old that 20 or more different people paid in the last hour looks like a mule, so payments to it go to review.

```yaml
id: MULE_NEW_PAYEE_BIG_INFLOW
checkpoint: PAYMENT
condition: |
  profile.payee.account_age_days < 7
    && profile.payee.distinct_payers_30d < 5
    && sum(payee, 1h) + txn.amount > 200000
action: REVIEW
mode: SHADOW
description: A week-old, normally quiet payee receiving over ₹2 lakh in an hour.
```

**In plain English:** a payee less than a week old, usually paid by fewer than five people a month, that would receive more than ₹2,00,000 within an hour including this payment, is reviewed.

### 13.3 Card testing (PRD §8, scenario 3)

```yaml
id: CARD_TEST_TINY_BURST_USER
checkpoint: PAYMENT
condition: |
  txn.amount <= 10 && count(user, 1m) >= 5
action: BLOCK
mode: LIVE
description: A tiny payment after 5+ attempts by the same user in the last minute.
```

**In plain English:** a payment of ₹10 or less, after five or more attempts by the same user in the last minute, is blocked.

```yaml
id: CARD_TEST_DEVICE_SPRAY
checkpoint: PAYMENT
condition: |
  count(device, 1h) >= 30                             # guard first: also prevents division by zero (§6.2)
    && sum(device, 1h) / count(device, 1h) < 50
action: CHALLENGE
mode: LIVE
description: One device made 30+ attempts this hour, averaging under ₹50 each.
```

**In plain English:** a device that made 30 or more payment attempts in the last hour with an average under ₹50 is challenged.

```yaml
id: CARD_TEST_PROBE_AMOUNTS
checkpoint: PAYMENT
condition: |
  txn.amount in [1, 2, 5, 10] && count(user, 1h) >= 3
action: CHALLENGE
mode: SHADOW
description: Typical probe amounts (₹1, ₹2, ₹5, ₹10) after 3+ attempts this hour.
```

**In plain English:** a payment of exactly ₹1, ₹2, ₹5 or ₹10, from a user who already tried three or more payments this hour, is challenged.

### 13.4 Payee-add spree (PRD §8, scenario 4)

```yaml
id: ADD_PAYEE_SPREE
checkpoint: ADD_PAYEE
condition: |
  count(user, 1h) >= 5
action: CHALLENGE
mode: LIVE
description: Adding a 6th (or later) payee within one hour.
```

**In plain English:** a user trying to add their sixth payee within an hour must prove it's them.

```yaml
id: SPREE_THEN_BIG_PAYMENT
checkpoint: PAYMENT
condition: |
  count(user, 24h, ADD_PAYEE) >= 3        # payees added in the last 24 h, read at PAYMENT (§7.3)
    && payee.is_new
    && pair_count(user, payee, 24h) == 0  # first payment to this payee today
    && txn.amount > 20000
action: REVIEW
mode: LIVE
description: After adding 3+ payees today, a first big payment to a new one.
```

**In plain English:** a user who added three or more payees today and now sends more than ₹20,000 to one of them for the first time is reviewed.

### 13.5 What became of earlier payments

```yaml
id: BLOCKLISTED_DEVICE_OR_PAYEE
checkpoint: PAYMENT
condition: |
  device.blocklisted || payee.blocklisted
action: BLOCK
mode: LIVE
description: Device or payee was involved in confirmed fraud.
```

**In plain English:** if the device or the payee was part of a confirmed fraud, block the payment.

```yaml
id: CARD_TEST_FAILURES
checkpoint: PAYMENT
condition: |
  failed_count(user, 1h) >= 5 && txn.amount <= 100
action: BLOCK
mode: SHADOW
description: Small payment after 5+ failed payments this hour.
```

**In plain English:** a small payment from a user whose last hour had five or more failed payments is blocked.

```yaml
id: PAYEE_CHARGEBACKS
checkpoint: PAYMENT
condition: |
  chargeback_count(payee, 24h) >= 3
action: REVIEW
mode: SHADOW
description: Three or more payments to this payee were taken back today.
```

**In plain English:** if three people took their money back from this payee today, a human looks at the next payment to them.

### 13.6 Rollout and segment

```yaml
id: MULE_MANY_PAYERS_P2P
checkpoint: PAYMENT
condition: |
  distinct_payers(payee, 1h) >= 15 && !saturated(payee, 1h)
action: REVIEW
mode: LIVE
description: Stricter mule threshold, being rolled out on person-to-person payments.
rolloutPercent: 10
segment: txn.merchant_category == "P2P"
```

**In plain English:** a stricter mule rule that applies only to person-to-person payments and is live for 10% of users (shadow for the rest) while the team checks its effect.

---

## 14. Feature catalog

Every name a rule can use. The compiler's name resolver and the LLM assistant's prompt (design doc §14.5, not built) are both generated from this list, so there is only one to update.

### 14.1 Fields

| Name | Type | Version | Checkpoints | Meaning |
|---|---|---|---|---|
| `txn.amount` | Money | V1 | PAYMENT | Payment amount. |
| `txn.merchant_category` | String | V1 | PAYMENT | Category sent by the caller; `""` if none. |
| `device.is_new` | Boolean | V1 | both | This user first used this device less than 24 hours ago (caller's flag). |
| `payee.is_new` | Boolean | V1 | both | This user has never paid this payee before (caller's flag). |
| `profile.user.exists` | Boolean | V1 | both | The user has a profile. |
| `profile.user.account_age_days` | Integer | V1 | both | Account age in days. Default 0. |
| `profile.user.txn_count_30d` | Integer | V1 | both | Payments in the last 30 days. Default 0. |
| `profile.user.avg_amount_30d` | Money | V1 | both | Average payment in the last 30 days. Default 0. |
| `profile.user.max_amount_30d` | Money | V1 | both | Largest payment in the last 30 days. Default 0. |
| `profile.payee.exists` | Boolean | V1 | both | The payee has a profile. |
| `profile.payee.account_age_days` | Integer | V1 | both | Payee account age in days. Default 0. |
| `profile.payee.distinct_payers_30d` | Integer | V1 | both | Different payers in the last 30 days. Default 0. |
| `profile.payee.is_merchant` | Boolean | V1 | both | Registered merchant. Default false. |
| `device.blocklisted` | Boolean | V2 | both | Device is on the blocklist. |
| `payee.blocklisted` | Boolean | V2 | both | Payee is on the blocklist. |

### 14.2 Functions

| Signature | Type | Version | Meaning |
|---|---|---|---|
| `count(user\|device\|payee, w [, checkpoint])` | Integer | V1 | Earlier requests by the entity in window `w`. |
| `sum(user\|device\|payee, w [, PAYMENT])` | Money | V1 | Total amount of earlier payment attempts in `w`. |
| `distinct_payers(payee, w [, checkpoint])` | Integer | V1 | Different users sending to this payee in `w`; the cap (10,000) if saturated. |
| `saturated(payee, w [, checkpoint])` | Boolean | V1 | The distinct-payers counter hit its cap. |
| `pair_count(user, payee, w [, checkpoint])` | Integer | V1 | Earlier requests from this user to this payee in `w`. |
| `pair_sum(user, payee, w [, PAYMENT])` | Money | V1 | Total amount from this user to this payee in `w`. |
| `success_sum(user\|device\|payee, w)` | Money | V2 | Amount of `SUCCESS` outcomes in `w`. |
| `failed_count(user\|device\|payee, w)` | Integer | V2 | Number of `FAILED` outcomes in `w`. |
| `chargeback_count(user\|device\|payee, w)` | Integer | V2 | Number of `CHARGEBACK` outcomes in `w`. |

`w` is `1m`, `1h` or `24h`. `checkpoint` is `PAYMENT` or `ADD_PAYEE`; when left out, it is the rule's own checkpoint.

### 14.3 Keywords and literals

| Name | Type | Meaning |
|---|---|---|
| `true`, `false` | Boolean | Boolean literals. |
| `in` | operator | List membership. |
| `user`, `device`, `payee` | (argument only) | Entity names inside function calls. |
| `PAYMENT`, `ADD_PAYEE` | (argument only) | Checkpoint names inside function calls. |
| `1m`, `1h`, `24h` | Duration | The three windows. |
| `123`, `10_000`, `99.50` | number | Money (rupees) or Integer, by context (§5.3). |
| `1.5` (in `*`) | Factor | Decimal multiplier, up to 4 decimal places (§5.4). |
| `"P2P"` | String | Text literal. |

---

## 15. Language versioning

- Each published rule set records the **language version** it was compiled with. This document defines language version **1**.
- V2 only **adds** names (functions and fields). Every V1 rule is still a valid V2 rule, so V2 does not need a new language version.
- Any change that would make a valid old rule invalid, or change what it means (for example, a new rounding rule), needs a new language version and an ADR. Old rule sets in the journal are always re-evaluated with the language version they were compiled with, so replay stays exact (FR-40).

---

## Implementation notes (M3)

How the compiler in `prahari-core` (package `io.github.airajena.prahari.core.rule`) maps onto this spec, and what building it taught.

- **Stages as in §9.** `Lexer` → `Parser` (syntax tree, `Node`) → `TypeChecker` (checked tree, `Expr`) → `CodeGen` (lambda tree). The feature plan is collected while type checking. Keeping a separate checked tree lets a slow reference interpreter evaluate the same tree as the lambdas, which is how test TS-03-A compares them.
- **Tokens are read lazily**, one at a time as the parser asks. So "the first error" really is the first in reading order, whether it is a bad character or bad grammar.
- **Literals wait for their type.** The checker holds a number literal as an exact decimal until it meets its neighbour, then converts it (rupees to paise, whole Integer, or factor). Literal-only parts such as `2 * 3` are folded exactly while waiting, so `txn.amount > 2 * 3` compares with 600 paise.
- **"The condition ended" errors point just past the last token**, not at the end of the text. YAML's `|` adds a trailing line break, and pointing at it would put the caret on an empty line (E1, E10).
- **Overflow checks don't allocate.** `Math.addExact` and friends throw a new exception each time, so `RuleMath` does the same checks by hand and throws one shared, stack-trace-free error (§8.4). A test checks that 100,000 evaluations, including the ERROR path, allocate 0 bytes.
- **The 64-counter limit was out of reach until V2.** Every counter V1 can express adds up to 42: `count` 18, `sum` 9, `distinct_payers` 6, `pair_count` 6, `pair_sum` 3. The counters of outcomes add 27, which makes 69, so now the limit matters.
- **Golden files** live in `prahari-core/src/test/resources/rules/golden/`. Regenerate them with `./gradlew :prahari-core:test -PupdateGolden` and review the diff.

---

## Decisions made in this document

These are gaps the earlier docs left open. Each is the smallest sensible choice. Please review.

1. **YAML shape.** The design doc has no YAML rule example, so this doc defines it, reusing the design doc's field names `rolloutPercent` and `segment` as top-level fields.
2. **Rule ID format.** `^[A-Z][A-Z0-9_]{2,63}$`, unique, can't be changed. The prefix `FALLBACK_` is reserved for fallback reason codes.
3. **`ALLOW` is not a valid rule action.** With "strictest wins" (FR-3) it could never change a decision. Rule actions are `CHALLENGE`, `REVIEW`, `BLOCK`.
4. **`id` and `checkpoint` can't change after creation.** To change them, create a new rule.
5. **New rules start as `DRAFT`.** Mode is changed through the admin API, not by editing.
6. **`segment` (V2) may use request fields only** (no counters, no profiles, no blocklist), and applies in `SHADOW` mode too. If the segment is false, the rule is skipped entirely (neither live nor shadow). Only the `rolloutPercent` holdout runs as shadow. `rolloutPercent` defaults to 100 and only matters in `LIVE` mode.
7. **Number literals take their type from context**: rupees next to Money, whole numbers next to Integer. Numbers may use `_` separators (`10_000`).
8. **Decimal factors** are stored scaled by 10,000 (max 4 decimal places). Money literals allow max 2 decimal places.
9. **One rounding rule for the whole language:** round to nearest, exact halves away from zero. This applies to factor multiplication and to all division, including Integer ÷ Integer. This differs from Java's truncating division (`7 / 2` is `4` in rules).
10. **Money ÷ Money is not allowed**, and neither is dividing by a decimal. Analysts use multiplication instead.
11. **Comparisons can't be chained**, and `!` binds tightly (Java-style).
12. **`#` starts a comment** inside a condition.
13. **Run-time overflow or division by zero makes the rule's result ERROR.** ERROR counts as no match ("fail open per rule"). It is recorded in the journal and in a metric.
14. **Optional checkpoint argument on counter functions** (`count(user, 24h, ADD_PAYEE)`). Without it, the counter uses the rule's own checkpoint. Counters are therefore kept per checkpoint. The feature plan has separate "read" and "add" lists per checkpoint, so a counter read only by another checkpoint's rules is still fed.
15. **`saturated(payee, w)`** is the name of the saturation check. When saturated, `distinct_payers` returns the cap (10,000).
16. **Profile field list:** `exists`, `account_age_days`, `txn_count_30d`, `avg_amount_30d`, `max_amount_30d` for users, and `exists`, `account_age_days`, `distinct_payers_30d`, `is_merchant` for payees, with the defaults in §7.2. [06 Data and storage](06-data-and-storage.md) must include these columns.
17. **`txn.amount` and `txn.merchant_category` exist only at `PAYMENT`.** Using them in an `ADD_PAYEE` rule is a compile error.
18. **Counters of outcomes:** `success_sum` (named in the design doc), `failed_count` (for card testing) and `chargeback_count` (for dishonest payees). None takes a checkpoint argument. **Blocklist checks** are the fields `device.blocklisted` and `payee.blocklisted` (the design doc names `device.blocklisted`).
19. **A decision lists the reason codes of all matched live rules,** not only the strictest one. They are ordered by strictest action, then by rule ID.
20. **Limits:** 4,000 characters, 200 nodes, depth 32, 100 list items, 256-character strings, 16 counter references per rule, 500 active rules and 64 distinct counters per rule set.
21. **The parser stops at the first syntax error. The type checker reports up to 20 errors.** Unknown names get a "did you mean" suggestion within 2 edits.
22. **Language version 1** is recorded with each rule set. V2 is additive and keeps version 1.
