# ADR-0013: Consumer retries, dead letters in the database, and replay

- **Status:** Accepted (refines points 3 and 4 of [ADR-0009](0009-delivery-semantics.md))
- **Date:** 2026-12-06

## Context
ADR-0009 sets the contract: at-least-once delivery, idempotent side effects, retries with backoff, then a DLT and
a replay tool. Implementing it raises concrete questions:

- **Blocking or non-blocking retries?** A blocking retry (seek back and retry the same offset) stalls the whole
  partition, so one bad booking delays every other booking that hashes to it.
- **Transient or poison?** A message that cannot be decoded will fail identically on every retry; retrying it only
  wastes time.
- **How does an operator see, fix and replay a dead letter?** A DLT topic alone gives no status (replayed? discarded?
  by whom?), cannot be queried by event id, and loses its content when topic retention expires.
- **Where does the idempotency logic live** so that every new consumer gets it right?

## Decision
1. **Idempotent consumer, shared library.** `libs/messaging` provides `ProcessedEvents.markProcessed(eventId, consumer)`:
   `INSERT … ON CONFLICT DO NOTHING` into `processed_event`, in the **same transaction** as the side effect. It is
   annotated `@Transactional(propagation = MANDATORY)`, so calling it outside a transaction fails at once instead of
   silently deduplicating in a separate transaction (which would make "processed" and "effect" non-atomic).
2. **Non-blocking retries with Spring Kafka `@RetryableTopic`, per consumer service:**
   `<topic>.<service>.retry-0` (1 s) → `retry-1` (10 s) → `retry-2` (60 s) → `<topic>.<service>.dlt`.
   The failing message moves aside and the partition keeps flowing. Topic names contain the consumer service, so
   one consumer's retries never re-deliver to another consumer group.
3. **Poison messages skip the retries.** The consumer reads raw `byte[]` and decodes in the adapter; a decode failure
   throws `PoisonMessageException`, which is in the `exclude` list and goes straight to the DLT. Reading raw bytes
   (instead of a deserializer in the container) also means the DLT keeps the **exact bytes** that failed, not a
   deserialization-error placeholder.
4. **Dead letters are stored in the consumer's database.** The `@DltHandler` writes a `dead_letter` row (consumer,
   source topic, DLT coordinates, key, payload, headers, event id/type, exception class and message, status
   `PARKED`). The insert is idempotent on `(dlt_topic, dlt_partition, dlt_offset)`, so a re-delivered DLT record is
   stored once. Spring Kafka's bookkeeping headers (`kafka_*`, `retry_topic-*`) are dropped; business headers are kept.
5. **Admin API** (shared, auto-configured): `GET /api/v1/admin/dead-letters?status=PARKED`, `GET /{id}`,
   `POST /{id}/replay`, `POST /{id}/discard {note}`. Status moves `PARKED → REPLAYED | DISCARDED` with a
   conditional update, so a letter is marked replayed once and a second replay gets 409 (two truly simultaneous
   replays could both publish before one wins the update; idempotent consumers absorb that duplicate).
6. **Replay re-publishes the original bytes to the source topic**, same key, original headers plus
   `tourledger-replay-of: <deadLetterId>`. If it fails again, it becomes a **new** dead letter linked to the first
   one (`replay_of`), giving the history of attempts. The replay producer is idempotent with `acks=all` and waits for
   the broker acknowledgement before marking the letter `REPLAYED`.

## Alternatives considered
| Option | Why not |
|---|---|
| **Blocking retries** (`DefaultErrorHandler` + backoff) | Simple and keeps strict order, but one bad message stalls the partition for the whole backoff. Kept for the ordering-critical saga reply listener (Phase 4), where a later reply must not overtake an earlier one. |
| **DLT topic only, replay by consuming it** | No status or audit, not searchable, data disappears with retention, and "replay" means writing a consumer under pressure. A table is queryable and is backed up with the service's data. |
| **Replay to the consumer's own `retry-0` topic** | Only this consumer would see it again, which is tidier. But it couples replay to retry-topic naming and Spring's retry headers. Re-publishing to the source topic is plain Kafka, and other consumer groups skip the duplicate by `eventId` (point 1). |
| **Kafka transactions for replay** (ADR-0009 wording) | The source of a replay is a DB row, not a Kafka record, so a Kafka transaction cannot make "publish + mark REPLAYED" atomic either. Order of operations gives the safe failure: publish and wait for the ack, *then* mark. A crash in between can publish twice, which idempotent consumers absorb. |
| **A base class for consumers** | Inheritance couples every listener to one shape. A small injectable `ProcessedEvents` bean plus `MANDATORY` propagation is easier to test and enforces the transaction boundary. |

## Consequences
- ➕ A poison or failing message never blocks other bookings; transient failures heal by themselves within ~71 s.
- ➕ Operators get a queryable, auditable dead-letter store and one-call replay, proven by integration tests
  (unknown recipient → retried → parked → fixed → replayed → notification sent; duplicate replay → 409).
- ➕ Any new consumer gets idempotency + DLT storage + admin API by adding the `messaging` dependency.
- ➖ Non-blocking retries give up per-key ordering **for the retried message only**. Acceptable because each
  consumer is idempotent and state-machine guarded.
- ➖ Retry topics multiply topic count (4 extra topics per consumer per source topic).
- ➖ Replaying to the source topic re-delivers to every consumer group; correctness relies on point 1.
- ➖ `processed_event` and `dead_letter` grow and need purging (`ProcessedEvents.purgeOlderThan`, scheduled from Phase 6). *Done in Phase 6: `ProcessedEventsRetentionJob`, 30 days; parked dead letters are a gauge + alert (ADR-0019).*

## How to defend it
> "Retries are non-blocking: a failing message moves to a retry topic so the rest of the partition keeps flowing,
> and poison messages skip retries entirely. Dead letters land in a table, not just a topic, so operators can search
> them, see their status, and replay or discard with an audit trail. Replay re-publishes the original bytes, and
> it's safe because every consumer dedupes on eventId in the same transaction as its side effect. I don't claim the
> replay is transactional: I publish, wait for the ack, then mark, and idempotency absorbs the rare duplicate."
