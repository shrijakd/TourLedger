# ADR-0008: Money as `long` minor units; one currency per booking

- **Status:** Accepted
- **Date:** 2026-12-06

## Context
Money flows through Java, Avro, Postgres and JSON, and the ledger must sum to **exactly** zero. `0.1 + 0.2 != 0.3`
in binary floating point. `BigDecimal("1.0").equals(BigDecimal("1.00"))` is `false`.

## Decision
- `Money(long amountMinor, Currency currency)` in the shared kernel: integer count of the currency's minor unit
  (cents; 0 decimals for JPY; 3 for KWD).
- Avro: `{amountMinor: long, currency: string}`. Postgres: `BIGINT` + `CHAR(3)`. JSON API: decimal string + currency.
- Parsing **rejects** extra precision (`10.005 EUR`) instead of rounding. Arithmetic uses `Math.*Exact` (overflow
  throws). Percentages round **HALF_EVEN**. Mixing currencies throws `CurrencyMismatchException`.
- **One currency per booking** (sell and cost). Multi-currency supplier costs need explicit FX postings
  (rate, source, timestamp) and are out of scope.

## Alternatives considered
| Option | Why not |
|---|---|
| `double` | Inexact. Disqualified for money. |
| `BigDecimal` everywhere | Exact, but scale-sensitive equality, heavier, and no native Avro/JSON mapping without a decimal logical type of fixed scale. Still used **inside** `Money` for parsing and percentage maths. |
| Avro `decimal` logical type | Requires fixed precision/scale per field, which does not fit currencies with 0 or 3 decimals. |
| Joda-Money / JSR-354 (Moneta) | Fine libraries; avoided to keep the shared kernel dependency-free, and the needed surface is small. |

## Consequences
- ➕ Exact sums: "trial balance = 0" is an integer comparison.
- ➕ Cheap, compact, identical representation in every layer.
- ➖ Must always carry the currency to interpret the number (enforced by the type).
- ➖ `long` caps at ~92 quadrillion minor units, which is far beyond any booking.

## How to defend it
> "Money is a long count of minor units plus a currency, everywhere: Java, Avro, Postgres. It's exact, cheap, and
> makes 'the ledger sums to zero' an integer check. Inputs with too much precision are rejected rather than rounded,
> overflow throws, and percentage rounding is banker's rounding to avoid bias across many lines."
