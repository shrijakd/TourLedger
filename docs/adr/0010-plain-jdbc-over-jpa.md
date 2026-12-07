# ADR-0010: Plain JDBC (JdbcClient) instead of JPA/Hibernate

- **Status:** Accepted
- **Date:** 2026-12-06

## Context
Every write in TourLedger is on a correctness-critical path: a saga step, an inventory decrement, a ledger posting.
For each of them we must be able to say *exactly* which SQL runs, in which transaction, and with which lock or
version check. The domain model is already separate from persistence (ADR-0005), so an ORM's main selling point,
mapping annotated domain classes, does not apply. The interesting queries are not CRUD:

- `UPDATE inventory SET held = held + ? ... WHERE ... AND version = ?` with a `CHECK (held + confirmed <= capacity)`;
- `UPDATE saga_instance ... WHERE saga_id IN (SELECT ... FOR UPDATE SKIP LOCKED) RETURNING saga_id`;
- `INSERT ... ON CONFLICT ... RETURNING *` for idempotent upserts.

## Decision
Persistence adapters use **Spring's `JdbcClient` / `JdbcTemplate` with hand-written SQL**, Flyway for the schema,
and explicit optimistic locking: every aggregate root carries a `version` column, every update is
`... WHERE id = ? AND version = ?`, and 0 rows updated means `OptimisticLockingFailureException`.

- One version per **aggregate** (on the root): changing any booking line bumps the booking's version, so two writers
  can never interleave changes to the same booking.
- Adapters map rows ↔ domain objects with small row mappers (`Booking.rehydrate(...)`), so there are no proxies and
  no lazy loading inside the domain.

## Alternatives considered
| Option | Why not |
|---|---|
| **Spring Data JPA / Hibernate** | Productive for CRUD, but the critical statements here would end up as native queries anyway. Dirty checking and flush ordering make the exact SQL and its timing implicit, lazy loading can issue queries outside the transaction, and `@Version` on a child entity doesn't protect the aggregate unless you remember `OPTIMISTIC_FORCE_INCREMENT`. |
| **Spring Data JDBC** | Closer to aggregates, but it deletes and re-inserts child collections on update and has limited support for `SKIP LOCKED` / `RETURNING` patterns. |
| **jOOQ** | Type-safe SQL is great; rejected only to avoid code generation in a portfolio repo. A natural upgrade path. |

## Consequences
- ➕ The SQL in a code review is the SQL in production; locking and fencing are visible in one place.
- ➕ No N+1 surprises or flush-ordering bugs; fast startup, small memory footprint.
- ➕ Testcontainers ITs run the same SQL against real Postgres (SKIP LOCKED, partial indexes, CHECKs).
- ➖ More mapping code, written by hand.
- ➖ Schema changes touch the SQL in the adapter (mitigated: one adapter per aggregate, covered by ITs).

## How to defend it
> "I'm not anti-ORM. But on this system every write is either a guarded counter, a lease claim or an idempotent
> upsert, and I want to see exactly what hits the database. My domain is already separate from persistence, so JPA's
> mapping wouldn't buy me much, and its implicit flushing and lazy loading are exactly the behaviour I'd have to work
> around. Optimistic locking is one `WHERE version = ?` per aggregate root, and the ITs prove it against real Postgres."
