# ADR-0009: At-least-once delivery + idempotency everywhere ("effectively once")

- **Status:** Accepted (retry, DLT and replay design refined by [ADR-0013](0013-consumer-retries-dlt-and-replay.md):
  replay is publish-then-mark with idempotent consumers, not a Kafka transaction)
- **Date:** 2026-12-06

## Context
The requirement says "exactly-once where Kafka supports it". Kafka's exactly-once semantics (idempotent producer +
transactions + `read_committed`) cover **Kafka → process → Kafka**. Our consumers mostly write to **Postgres** or
call **HTTP**, which Kafka transactions cannot include. Pretending otherwise is a common interview trap.

## Decision
1. **Delivery is at-least-once end to end.** Producers retry; consumers commit offsets after processing.
2. **Every side effect is idempotent:**
   - Consumers: insert `processed_event(event_id, consumer)` **in the same DB transaction** as the side effect.
     A duplicate violates the primary key, so it is skipped and its offset committed.
   - HTTP to suppliers and the PSP: deterministic idempotency keys (`sagaId:lineId:action`).
   - Public payment API: mandatory `Idempotency-Key` header with a stored response.
   - Ledger: journal entries keyed by source `eventId` (unique constraint).
3. **Kafka EOS is used where it applies:**
   - Idempotent producers everywhere (no broker-level duplicates from producer retries).
   - `isolation.level=read_committed` on consumers.
   - Kafka transactions for Kafka-to-Kafka processing. (The DLT replay reads from a DB table, so it is
     publish-then-mark instead; see ADR-0013.)
   - Kafka Connect exactly-once **source** support (KIP-618) for Debezium is evaluated in Phase 3 as an
     optimisation that reduces duplicates. **Correctness never depends on it.**
4. **Retries with exponential backoff, then DLT** per consumer group; a replay tool re-publishes DLT messages after a fix.

## Alternatives considered
| Option | Why not |
|---|---|
| At-most-once (commit before processing) | Loses messages on crash, which is unacceptable for money. |
| Rely on Kafka EOS alone | Doesn't cover DB or HTTP side effects; a consumer that writes to Postgres and commits offsets in a Kafka transaction is still not atomic. |
| Store offsets in the DB with the side effect (manual offset management) | Valid and truly atomic, but complex (seek on assignment, custom rebalance listener). The processed-event table gets the same result with standard Spring Kafka. |

## Consequences
- ➕ Correct under every crash/redelivery combination; easy to reason about ("duplicates are allowed, double effects are not").
- ➕ Works across Kafka, DB and HTTP uniformly.
- ➖ `processed_event` tables grow and need TTL purging (older than topic retention + safety margin).
- ➖ Every new consumer must follow the pattern (provided by the shared `libs/messaging` module in Phase 3, and tested).

## How to defend it
> "Kafka's exactly-once covers read-process-write *within Kafka*. My consumers write to Postgres and call HTTP, so I
> don't claim exactly-once delivery. I claim effectively-once *effects*: at-least-once delivery, plus every side
> effect deduplicated by an idempotency key in the same transaction. I still use what Kafka offers, like idempotent
> producers, read_committed, transactions for the replay tool, and possibly Connect's EOS source mode, as an
> optimisation and not a correctness crutch."
