# ADR-0002: Transactional outbox, published by Debezium CDC

- **Status:** Accepted
- **Date:** 2026-12-06

## Context
A service must change its state **and** publish an event about it. Doing both directly (the "dual write":
`repository.save()` then `kafkaTemplate.send()`) cannot be made atomic:

- commit DB, crash before send → **event lost** (ledger never hears about the payment);
- send, then DB rollback → **phantom event** (ledger books money for a payment that doesn't exist).

## Decision
**Transactional outbox + change data capture:**

1. In the **same local DB transaction** as the business change, insert a row into `outbox`
   (id = eventId, aggregate id = Kafka key, destination topic, Avro payload bytes, `traceparent`).
2. **Debezium** (Kafka Connect, Postgres `pgoutput` logical decoding) tails the WAL for the `outbox` table only and
   publishes each row through the **Outbox EventRouter** SMT to the topic named in the row, keyed by `aggregate_id`,
   with `eventType` and `traceparent` copied into Kafka headers.
3. Outbox rows are kept for 7 days (audit, debugging, manual replay) and purged by a retention job.

Postgres is configured with `wal_level=logical`, a dedicated publication per service (`FOR TABLE outbox`), a
dedicated `debezium` role (REPLICATION + SELECT on `outbox` only), and `max_slot_wal_keep_size=2GB`.

## Alternatives considered
| Option | Why not |
|---|---|
| **Dual write** | Not atomic (see Context). |
| **Polling publisher** (scheduler `SELECT * FROM outbox WHERE published = false`) | Simple and valid. But polling adds latency (poll interval) and DB load, and needs careful locking for multiple instances and ordering. CDC reads the WAL: commit order preserved, near-zero latency, no extra queries. Kept as a documented fallback. |
| **Kafka transactions + DB transaction (ChainedTransactionManager)** | Best-effort 1PC, not atomic: a crash between the two commits still loses or duplicates. The chained manager is deprecated for this reason. |
| **Event sourcing** (events *are* the state) | Solves dual write by construction but is a far larger paradigm shift: projections, snapshots, upcasting. Overkill for this domain. |
| **Postgres LISTEN/NOTIFY** | Not durable: notifications are lost if no listener is connected. |

## Consequences
> **Phase 7 note.** The heartbeat (`heartbeat.interval.ms`) needs `value.converter.delegate.converter.type`:
> `BinaryDataConverter` cannot serialize the heartbeat's `Struct`, and the task failed about 10 s after start. The
> heartbeat topics are created explicitly by `infra/kafka/create-topics.sh`. Found by running the real platform
> ([report](../performance-and-chaos.md#findings), F1).

- ➕ Atomicity: an event exists **if and only if** its transaction committed (guarantee G2).
- ➕ Per-aggregate ordering preserved (WAL order + key = aggregate id).
- ➕ Trace context survives the async hop via headers.
- ➖ At-least-once: after a Connect crash, events since the last committed offset are re-published, so **consumers must
  be idempotent** (ADR-0009).
- ➖ Operational weight: Kafka Connect cluster, replication slots. **An abandoned replication slot retains WAL
  forever.** That is why `max_slot_wal_keep_size` exists (trade-off: if exceeded, the slot is invalidated and the
  connector must be re-created; the 7-day outbox retention allows a manual re-publish).
- ➖ Schema of the outbox table becomes a contract between the service and the connector config.

## How to defend it
> "Dual writes can't be atomic, so the event goes into an outbox table in the same transaction as the state change.
> Debezium tails the WAL instead of polling, which keeps commit order with near-zero latency and no polling load.
> That gives at-least-once publishing, so every consumer dedupes on eventId. The operational risk I watch is
> replication slot lag filling the disk, which is why `max_slot_wal_keep_size` is set and slot lag is on the dashboard."
