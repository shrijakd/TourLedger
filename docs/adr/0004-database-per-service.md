# ADR-0004: Database per service (one Postgres server locally)

- **Status:** Accepted
- **Date:** 2026-12-06

## Context
Services must evolve their schemas independently, and a bug or load spike in one must not corrupt or starve another.
Shared tables are the most common way "microservices" quietly become a distributed monolith.

## Decision
- Each service owns **one PostgreSQL database** and one login role that owns it. Flyway migrations live inside the
  service. No service connects to another's database; `CONNECT` is revoked from `PUBLIC`.
- Data crosses boundaries only via APIs or events. Read models that need another context's data build their own
  copy from events.
- **Locally**, all databases run on **one Postgres server** (`infra/postgres/init`) to keep the laptop footprint small.
  **In Kubernetes**, each service gets its own instance (Helm values, Phase 8) or a managed database.

## Alternatives considered
| Option | Why not |
|---|---|
| **Shared database, shared schema** | Couples deploys and schemas; one service's migration can break another; no clear ownership. |
| **Schema per service in one database** | Better, but cross-schema joins are one `GRANT` away and tempt shortcuts; a shared connection limit and WAL make failures shared. |
| **One Postgres container per service locally** | Most faithful, but 5 Postgres containers plus Kafka x3 overload a laptop. Isolation by database + role is enforced, so the code is identical either way. |

## Consequences
- ➕ Independent schema evolution; clear data ownership; per-service tuning and scaling.
- ➕ Debezium captures exactly one database per connector, with a minimal-privilege role.
- ➖ No cross-service joins or transactions, hence sagas (ADR-0001) and events (ADR-0002).
- ➖ Reporting across services needs event-fed read models (the ledger is one).
- ➖ Locally, all services share one server's CPU/IO and `max_connections` (set to 300).

## How to defend it
> "Each service owns its data, and the only way in is its API or its events. Locally they share one Postgres
> *server* to save memory, but each has its own database and role, and CONNECT is revoked from public, so the code
> can't cheat. In Kubernetes they get separate instances. The price is no cross-service transactions, which is
> exactly what the saga and outbox exist to handle."
