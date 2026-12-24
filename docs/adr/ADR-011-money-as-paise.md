# ADR-011: Money as `long` paise

Status: Accepted | Date: 2026-12-24 | Deciders: Aira Jena

## Context

Prahari handles money amounts everywhere: request amounts, `sum` counters, rule thresholds ("over ₹10,000"), the fallback threshold (₹2,000), and profile facts like "biggest payment in 30 days".

₹1 = 100 paise. The smallest amount that matters is one paisa.

The forces:

- **Exactness.** Sums and comparisons must be exactly right. A rule `amount > 1000000` must never be wrong because of rounding.
- **Determinism.** Replay must produce exactly the same sums (FR-41).
- **No allocation on the hot path** (NFR-7). Counters add amounts on every request.
- **Simplicity.** Money code should be boring.

### Why not `double`? The classic example

Computers store `double` in binary. Many simple decimal numbers, like 0.1, can't be stored exactly in binary, just like 1/3 can't be written exactly in decimal.

```java
System.out.println(0.1 + 0.2);          // prints 0.30000000000000004
System.out.println(0.1 + 0.2 == 0.3);   // prints false
```

Now picture a `sum` counter adding thousands of rupee amounts like 199.99 as `double`s. Tiny errors pile up, and a rule like `sum(user, 24h) > 50000` could flip on a rounding error.

## Options considered

| Option | Pros | Cons |
|---|---|---|
| **`long` paise** (whole numbers of paise) | Exact for adding and comparing. A primitive: no objects, no allocation. Fastest possible math. A `long` holds up to about 9.2 × 10^18 paise, so `sum` counters can't realistically overflow. Fits naturally in protobuf `int64`. | Must convert at the edges (₹ to paise). Easy to mix up rupees and paise if names are unclear. Division and percentages need care, because integer division drops the remainder. Only works for currencies with a fixed smallest unit. |
| `double` rupees | Easy to write. Looks natural. | Rounding errors, as shown above. Never acceptable for money. |
| `BigDecimal` everywhere | Exact decimal math with full control over rounding. The usual choice in accounting code. | Every value and every addition creates a new object. That breaks the allocation-free hot path (NFR-7) and adds GC work. Slower. Clumsier code (`a.add(b).compareTo(c) > 0`). |

## Decision

**All money inside Prahari is a `long` number of paise.** No `double` or `float` anywhere money is involved.

- The decision API carries amounts as `int64` paise ([API spec](../05-api-spec.md)).
- Counters store sums as `long` paise.
- Fields and variables that hold money end in `Paise` (for example `amountPaise`), so nobody confuses units.
- `BigDecimal` is allowed only at the edges, if ever needed (for example, formatting a report), never on the hot path.

## Consequences

**Good**
- Exact sums and comparisons. Replay matches bit for bit.
- No allocation, which keeps the shard path clean (NFR-7).
- Simple, fast code.

**Bad**
- **Unit confusion is possible.** A threshold written as 50000 could mean ₹50,000 or ₹500. The naming rule above helps in code. For rule text, see the gap below.
- **Integer division truncates.** If a rule ever compares against a fraction (for example "amount > 1.5 × average"), the compiler must define how that's computed. We'll keep money math to addition and comparison where possible.
- **Single currency.** Prahari assumes INR. Other currencies have different smallest units, which would need a currency field and per-currency handling. Out of scope.

**Gap filled here (smallest sensible choice):** the design doc's example rule `sum(user, 24h) > 50000` doesn't say whether rule text is in rupees or paise. That belongs to the [rule language spec](../04-rule-language-spec.md). Whatever it chooses, the compiler converts rule literals to paise once at compile time, so the engine only ever sees paise.

**What we must now do**
- A build check or code review rule: no `double`/`float` in money-related code.
- Unit tests for edge amounts: 0, 1 paisa, the fallback threshold exactly (₹2,000 = 200,000 paise, which must `ALLOW` per FR-8), and very large sums.

## How we'll know if this was wrong

- If we ever need multiple currencies, or sub-paisa values (for example, fee calculations), revisit with a new ADR.
- If a unit mix-up bug reaches a test or benchmark result, add a small `Money` value type at the API boundary (still `long` inside).

## Interview angle

- **"Why not `double` for money?"** Binary floating point can't represent values like 0.1 exactly: `0.1 + 0.2` is `0.30000000000000004`. Errors accumulate in sums. Integer paise are exact.
- **"Why not `BigDecimal`?"** It's exact, but every operation creates a new object. My counter path is allocation-free by design, and `long` paise give exactness without the garbage.
- **"Can a `long` overflow?"** Its maximum is about 9.2 × 10^18 paise, roughly ₹9 × 10^16. A 24-hour sum would never get near it.

## Related

- [Design doc](../03-design-doc.md) §7 (counter types: sum in paise), §15 ("Money is always integer paise")
- FR-8, FR-15, FR-41, NFR-7 in the [requirements spec](../02-requirements-spec.md)
- [ADR-010](ADR-010-twelve-bucket-windows.md)
- [Glossary](../glossary.md): allocation-free, deterministic
