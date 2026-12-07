# Event Catalogue

The source of truth is code: Avro schemas in [`libs/event-schemas/src/main/avro`](../libs/event-schemas/src/main/avro).
`SchemaConventionsTest` enforces the rules below at build time; Schema Registry enforces compatibility at runtime.

---

## 1. Topics

| Topic | Kind | Partitions | Key | Retention | Producer | Consumers |
|---|---|---|---|---|---|---|
| `tourledger.booking.events` | events | 12 | `bookingId` | 7 d | booking-service | ledger, notification |
| `tourledger.payment.commands` | commands | 12 | `bookingId` | 7 d | booking-service (saga) | payment |
| `tourledger.payment.events` | events | 12 | `bookingId` | 7 d | payment-service | booking (saga replies), ledger, notification |
| `tourledger.ledger.events` | events | 6 | `supplierId` / `businessDate` | 30 d | ledger-service | notification |

All topics: replication factor 3, `min.insync.replicas=2`, `cleanup.policy=delete`, created explicitly by
[`infra/kafka/create-topics.sh`](../infra/kafka/create-topics.sh) (`auto.create.topics.enable=false`).

**Naming**: `tourledger.<bounded-context>.<events|commands>`. One topic per context and kind, holding several event
types, so that **all messages about one booking land in one partition in order** (key = `bookingId`). One topic per
event type would lose cross-type ordering: a consumer could see `BookingCancelled` before `BookingConfirmed`.

**Commands vs events**: an *event* is a fact in the past tense with any number of listeners (`PaymentCaptured`).
A *command* is an imperative request with exactly one handler (`ChargeCustomer`). Commands live in their own topic
so their single consumer and its permissions are explicit.

### Retry and dead-letter topics (implemented in Phase 3, [ADR-0013](adr/0013-consumer-retries-dlt-and-replay.md))
Per consuming service, so one consumer's poison message never blocks another's:

```
<source-topic>.<consumer-service>.retry-0     (backoff 1 s)
<source-topic>.<consumer-service>.retry-1     (backoff 10 s)
<source-topic>.<consumer-service>.retry-2     (backoff 60 s)
<source-topic>.<consumer-service>.dlt         (stored in the consumer's dead_letter table; admin replay API)
```

e.g. `tourledger.booking.events.notification-service.retry-0`. Created by the consuming service at startup
(same partitions and replication as the source). Poison messages (undecodable bytes) skip the retry topics.

| Consumer | Source topic(s) | Retries | Why |
|---|---|---|---|
| notification-service | booking.events | non-blocking (retry topics) | notifications are independent |
| ledger-service | booking.events, payment.events | non-blocking (retry topics) | every journal entry balances on its own, order irrelevant |
| booking-service (saga replies) | payment.events | **blocking** (~30 s), then `….booking-service.dlt` | a refund reply must never overtake its capture |
| payment-service | payment.commands | **blocking** (~30 s), then `….payment-service.dlt` | a refund command must never overtake its charge |

Blocking consumers skip the retries for poison messages and rule violations (idempotency-key reuse, refused
replies), see [ADR-0014](adr/0014-payment-step-and-unknown-outcomes.md).

Note: non-blocking retry topics give up strict per-key ordering for the retried message. That is acceptable because
every consumer is idempotent and state-machine guarded (a late `PaymentCaptured` for an already-failed saga is
detected and refunded). Ordering-critical consumers (the saga reply listener) use **blocking** retries instead.

---

## 2. Messages

| Message | Kind | Topic | Producer | Consumers | Meaning |
|---|---|---|---|---|---|
| `BookingRequested` | event | booking.events | booking | notification | Saga started for a booking request |
| `BookingConfirmed` | event | booking.events | booking | ledger, notification | All lines confirmed and paid |
| `BookingFailed` | event | booking.events | booking | notification | Saga aborted; **published only after all compensation finished** |
| `BookingCancelled` | event | booking.events | booking | ledger, notification | Confirmed booking cancelled, **published only after every line is released and the refund is done**; quote fixed at request time, per-line cost + penalty (Phase 5) |
| `ChargeCustomer` | command | payment.commands | booking (saga) | payment | Charge the customer; `idempotencyKey = <sagaId>:charge` |
| `RefundPayment` | command | payment.commands | booking (saga) | payment | Compensation, full amount: `idempotencyKey = <sagaId>:refund`. Customer cancellation, partial amount: `<sagaId>:cancel-refund` (Phase 5) |
| `PaymentCaptured` | event | payment.events | payment | booking, ledger, notification | Money captured |
| `PaymentFailed` | event | payment.events | payment | booking, notification | Definitive decline (not a timeout) |
| `PaymentRefunded` | event | payment.events | payment | booking, ledger, notification | Money returned |
| `SupplierPayoutCompleted` | event | ledger.events | ledger | notification | Agency paid a supplier |
| `ReconciliationCompleted` | event | ledger.events | ledger | notification (ops alert) | Daily reconciliation result |

### Envelope: every message starts with `metadata: EventMetadata`

| Field | Purpose |
|---|---|
| `eventId` (UUID) | **Consumer idempotency key** (`processed_event` primary key). Equal to the outbox row id. |
| `eventType` | Simple name; lets generic tooling (DLT replay) route without deserialising the body. |
| `occurredAt` | Business time (UTC), not publish time. |
| `producer` | Logical service name. |
| `correlationId` | One business flow (= `sagaId` for bookings). Joins logs, traces and events. |
| `causationId` | `eventId` of the message that caused this one: lets you rebuild the causal chain. |

### Kafka headers (set by Debezium's outbox EventRouter)

| Header | Source column | Purpose |
|---|---|---|
| `id` | `outbox.id` | Event id (duplicate of metadata, cheap to read) |
| `eventType` | `outbox.event_type` | Routing / filtering without deserialising |
| `aggregateType` | `outbox.aggregate_type` | e.g. `Booking`, `Payment` |
| `traceparent`, `tracestate` | `outbox.traceparent`, `outbox.tracestate` | **W3C trace context across the CDC hop**: the consumer continues the producer's trace |

---

## 3. The outbox table (one per producing service: booking, payment and ledger, written by `libs/messaging` `OutboxWriter`)

```sql
CREATE TABLE outbox (
    id             UUID         PRIMARY KEY,          -- = metadata.eventId
    aggregate_type VARCHAR(64)  NOT NULL,             -- Booking, Payment, Payout ...
    aggregate_id   VARCHAR(64)  NOT NULL,             -- Kafka message key (bookingId)
    event_type     VARCHAR(128) NOT NULL,             -- BookingConfirmed ...
    topic          VARCHAR(255) NOT NULL,             -- destination topic, used by EventRouter routing
    payload        BYTEA        NOT NULL,             -- Avro, Confluent wire format (magic byte + schema id + body)
    traceparent    VARCHAR(55),
    tracestate     VARCHAR(512),
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);
-- Debezium only needs this one table:
CREATE PUBLICATION booking_outbox_pub FOR TABLE outbox;
GRANT SELECT ON outbox TO debezium;
```

The service serialises the payload **itself** with `KafkaAvroSerializer` (which registers or validates the schema in
Schema Registry) and stores the bytes. Connect forwards them untouched (`BinaryDataConverter`). Two benefits:
a schema violation fails the **business transaction** (fail fast, at the source) instead of failing later inside
Connect; and Connect needs no Avro plugins. See [ADR-0002](adr/0002-transactional-outbox-with-debezium.md) and
[ADR-0003](adr/0003-avro-schema-registry.md).

Connector configs: [`booking-outbox.json`](../infra/debezium/connectors/booking-outbox.json),
[`payment-outbox.json`](../infra/debezium/connectors/payment-outbox.json),
[`ledger-outbox.json`](../infra/debezium/connectors/ledger-outbox.json) (one slot and publication per database).
Rows are purged by a retention job (kept 7 days for audit and debugging), not deleted in the same transaction.
The whole relay path (Flyway publication + grant → Debezium → EventRouter → Kafka, byte-identical payload, `id` and
`eventType` headers) is verified by the opt-in `OutboxDebeziumE2E` test (`mvn -Pe2e …`), using the committed
connector JSON and Postgres init script.

### Consumer-side tables (every consuming service, provided by `libs/messaging`)

| Table | Key | Purpose |
|---|---|---|
| `processed_event` | `(event_id, consumer)` | Idempotent consumer: inserted in the same transaction as the side effect; a conflict means "already done" (notification, booking) |
| `dead_letter` | `id`; unique `(dlt_topic, dlt_partition, dlt_offset)` | Messages that exhausted retries or were poison: exact bytes + headers + error, status `PARKED → REPLAYED / DISCARDED` |

payment-service and ledger-service deduplicate on a **business key** instead of `eventId`: the command's
idempotency key, and the journal entry's `source_key` (`PaymentCaptured:<paymentId>` ...). That also catches the
same fact re-sent under a new eventId.

A replayed message carries the header `tourledger-replay-of: <deadLetterId>`; if it fails again, the new dead letter
links to the old one (`replay_of`).

---

## 4. Schema rules (enforced by `SchemaConventionsTest`)

1. Every message's **first field is `metadata: EventMetadata`**.
2. Namespace = `com.tourledger.<events|commands>.<context>`, and it matches the folder; file name = record name.
3. Optional fields are `["null", T]` **with `"default": null`**.
4. Every enum's first symbol and default is `UNKNOWN`, so an old consumer reading a newly added symbol decodes
   `UNKNOWN` instead of crashing.
5. Every message has a `doc`.
6. Money is `{amountMinor: long, currency: string}`, never floating point.

## 5. Evolution policy

- Schema Registry compatibility: **`FULL_TRANSITIVE`** (set globally in compose). Each new version must be both
  backward- and forward-compatible with **all** previous versions, so producers and consumers deploy in any order.
- Allowed: add an optional field with a default; remove a field that has a default; add an enum symbol (thanks to
  the `UNKNOWN` default); add documentation.
- Not allowed: rename a field, change a field's type, remove a field without a default, make an optional field required.
- **Breaking change** = new message name (`BookingConfirmedV2`) published **alongside** the old one until all
  consumers migrate, then the old one is retired. Topics are not versioned. Messages are.
- Subject naming: **`TopicRecordNameStrategy`** (`<topic>-<record full name>`), because a topic carries several
  record types. With the default `TopicNameStrategy`, the second event type on a topic would be rejected as
  "incompatible".

### Evolution in practice (Phase 4)
`BookingLine.supplierCountry` was added as `["null", "string"]` with `"default": null`: old consumers ignore it, new
consumers reading old events get `null` (ledger then falls back to a Saturday/Sunday calendar for payouts).
`BookingConfirmed.paymentId`, optional since Phase 1, is now filled.

### Evolution in practice (Phase 5)
`BookingCancelled` gained `cancellationDate` (`["null", date]`, default `null`) and `lines` (array of
`CancelledLine {lineId, supplierId, cost, penalty}`, default `[]`). Both are FULL_TRANSITIVE compatible: an old
reader ignores them, a new reader of an old event gets `null` / an empty list, and the ledger then reverses only the
refunded revenue. No `BookingCancelled` was ever produced before Phase 5, but the rule is followed anyway.

**Build gotcha:** `avro-maven-plugin` only regenerates schemas whose `.avsc` changed. A record that *embeds* the
changed one (`BookingConfirmed` embeds `BookingLine`) keeps the old embedded schema in its generated `SCHEMA$`, so
the new field silently disappears on serialisation. After changing a shared record, build with `clean`.
