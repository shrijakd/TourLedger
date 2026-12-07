# TourLedger: Architecture

> **TourLedger: Zero-Loss Booking & Payments Core.** A group-tour booking platform where a booking reserves
> many suppliers (hotels, coaches, guides, trains, restaurants, entrances...) at once and must **fully succeed
> or be fully compensated**, while every cent paid in or out is recorded in a double-entry ledger.

---

## 1. Goals, guarantees and non-goals

### The four guarantees this system is built to prove

| # | Guarantee | Mechanism | Proven by (phase) |
|---|-----------|-----------|-------------------|
| **G1** | **No partial bookings.** A booking ends either with *every* supplier line confirmed or *no* supplier holding anything for it. | Orchestrated saga + compensations; `Booking` aggregate refuses to `fail()` while any line may still hold inventory. | Domain tests (1), saga ITs (2–3), chaos tests (7) |
| **G2** | **No lost messages.** Anything committed is eventually published. | Transactional outbox + Debezium CDC; Kafka RF=3, `min.insync.replicas=2`, `acks=all`. | Chaos: kill service / broker / Connect mid-saga (7) |
| **G3** | **No duplicated side effects.** No double charge, no double hold, no double ledger posting. | Idempotency keys on every side-effecting hop; `processed_event` table on every consumer. | Redelivery + retry tests (3–4), chaos (7) |
| **G4** | **Money always balances.** | Double-entry journal (each entry sums to zero) + daily reconciliation against payment records. | Ledger property tests (4), reconciliation report (4/7) |

### Non-functional targets (verified in Phase 7, numbers go in the README)

| Metric | Target (laptop, docker compose) |
|---|---|
| Booking requests accepted | ≥ 1,000 req/s sustained |
| p99 accept latency (`POST /bookings` → `202`) | < 150 ms at 1,000 req/s |
| p99 saga completion (request → `CONFIRMED`) | < 2 s with suppliers at 50–200 ms latency |
| Lost / duplicated bookings or charges under chaos | **0** (asserted by an invariant checker, not eyeballed) |
| RPO for acknowledged requests | 0 |
| Recovery after a single service crash | < 60 s, saga resumes where it stopped |

How each target is measured, and what has been measured so far:
**[performance and chaos report](performance-and-chaos.md)** ([ADR-0020](adr/0020-load-and-chaos-verification.md)).

### Non-goals
- Real supplier integrations, real PSP, FX conversion, tax, multi-tenant billing.
- A UI. The API (OpenAPI) is the product surface.
- Revenue recognition at departure date (simplified to confirmation date; see domain model).

---

## 2. System context

```mermaid
flowchart LR
    agent([Travel agent / customer app])
    ops([Finance & ops])

    subgraph TourLedger
        gw[api-gateway<br/>routing · JWT · rate limit]
        bs[booking-service<br/>tours · bookings · SAGA orchestrator]
        ss[supplier-service<br/>mock suppliers · inventory · holds]
        ps[payment-service<br/>charges · refunds · idempotency]
        ls[ledger-service<br/>double-entry · payouts · reconciliation]
        ns[notification-service<br/>e-mail over SMTP]
    end

    kc[(Keycloak)]
    redis[(Redis)]
    smtp[(SMTP<br/>Mailpit locally)]
    kafka{{Kafka x3 · KRaft}}
    sr[(Schema Registry)]
    dbz[Kafka Connect<br/>Debezium]

    agent -->|HTTPS + JWT| gw
    ops -->|reports| gw
    gw -.->|JWKS: verify token signatures| kc
    gw -.->|token buckets| redis
    gw --> bs
    gw --> ps
    gw --> ls

    bs -->|sync HTTP<br/>timeout · circuit breaker · retry| ss

    bs -->|outbox rows| dbz
    ps -->|outbox rows| dbz
    ls -->|outbox rows| dbz
    dbz -->|publish| kafka

    kafka -->|payment.commands| ps
    kafka -->|payment.events| bs
    kafka -->|booking / payment events| ls
    kafka -->|booking / payment / ledger events| ns
    kafka -.->|schemas| sr
    ns -->|e-mail| smtp
```

Phase 5: agents and ops log in at Keycloak and call the gateway with a bearer JWT. The gateway is the only component
that sees tokens; services receive the caller as `X-Customer-Id` / `X-User-Roles`
([ADR-0016](adr/0016-edge-authentication-and-identity-propagation.md)) and requests are rate-limited per customer
in Redis ([ADR-0017](adr/0017-rate-limiting.md)).

## 3. Services and data ownership

| Service | Responsibility | Owns (database) | Inbound | Outbound |
|---|---|---|---|---|
| **api-gateway** | Single entry point: JWT validation (Keycloak), route-level roles, identity headers, Redis token-bucket rate limiting per customer, correlation id | none (Redis for buckets) | HTTPS + bearer JWT | HTTP to services (`X-Customer-Id`, `X-User-Roles`, `X-Correlation-Id`; no token) |
| **booking-service** | Tours, booking API, **saga orchestrator**, cancellations (quote, partial refund, release), ownership checks | `booking_db`: tours, bookings, booking_lines, saga_instance, outbox, processed_event | REST, `payment.events` | HTTP → supplier-service; outbox → `booking.events`, `payment.commands` |
| **supplier-service** | Simulates 10 supplier types: inventory/allotments, holds with TTL, confirmations; configurable latency and failure rate | `supplier_db`: inventory (version column + CHECK), holds keyed by idempotency key | REST (hold / confirm / release) | none |
| **payment-service** | Customer charges & refunds; **Idempotency-Key** on API and commands | `payment_db`: payments, idempotency_record, outbox, processed_event | REST, `payment.commands` | outbox → `payment.events` |
| **ledger-service** | Double-entry journal, supplier payouts on working days, daily reconciliation | `ledger_db`: accounts, journal_entry, posting, payout, outbox, processed_event | `booking.events`, `payment.events` | outbox → `ledger.events` |
| **notification-service** | One e-mail per booking event (received, confirmed, failed, cancelled) | `notification_db`: customer_contact, notification, processed_event, dead_letter | `booking.events` | SMTP (Message-ID = notification id) |

**Rule:** no service reads another service's database. Data crosses boundaries only as API calls or events.
(See [ADR-0004](adr/0004-database-per-service.md).)

---

## 4. How services talk, and why

| Interaction | Style | Why this style |
|---|---|---|
| Client → booking | **Async request**: `POST /bookings` → `202 Accepted` + `Location`, then poll `GET /bookings/{id}` (or receive a notification) | A booking touches 3–60 slow external suppliers. Holding an HTTP connection open for that is fragile and kills throughput. Accepting durably and processing asynchronously is how real booking engines work. |
| booking → supplier-service | **Sync HTTP** + Resilience4j (timeout, circuit breaker, bounded retry, bulkhead) + idempotency key per step | Real supplier APIs (hotel channel managers, coach operators) are synchronous request/response. This is where circuit breakers make sense. |
| booking → payment | **Async command** over Kafka (`ChargeCustomer`, `RefundPayment`) via outbox | Payment is ours. Going through the outbox means the command is never lost even if payment-service is down; it simply runs when it comes back. |
| payment → booking | **Async reply event** (`PaymentCaptured` / `PaymentFailed`) | Saga reply channel; consumed idempotently. |
| booking/payment → ledger, notification | **Domain events** (pub/sub) | Downstream services react to facts; the producer doesn't know or care who listens. |

Details and trade-offs: [ADR-0007](adr/0007-saga-step-transports.md).

---

## 5. The booking saga

### 5.1 Happy path (final shape, after Phase 4)

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant B as booking-service
    participant BDB as booking_db
    participant S as supplier-service
    participant K as Kafka (via Debezium)
    participant P as payment-service
    participant L as ledger-service

    C->>B: POST /bookings (Idempotency-Key)
    B->>BDB: TX { booking PENDING, saga STARTED, outbox BookingRequested }
    B-->>C: 202 Accepted, Location: /bookings/{id}

    par one hold per supplier line (parallel, virtual threads)
        B->>S: PUT /holds/{sagaId}:{lineId}  (idempotent)
        S-->>B: 201 HELD (expires in 15 min)
    end
    B->>BDB: TX { lines HELD, saga CHARGING, outbox ChargeCustomer }
    BDB--)K: payment.commands
    K--)P: ChargeCustomer (key=sagaId:charge)
    P->>P: TX { payment CAPTURED, processed_event, outbox PaymentCaptured }
    P--)K: payment.events
    K--)B: PaymentCaptured
    B->>S: POST /holds/{sagaId}:{lineId}/confirm  (idempotent)
    S-->>B: 200 CONFIRMED, supplierRef
    B->>BDB: TX { booking CONFIRMED, saga COMPLETED, outbox BookingConfirmed }
    BDB--)K: booking.events
    K--)L: PaymentCaptured, BookingConfirmed → balanced journal entries
```

Phase 2 implements the saga without the payment step (hold → confirm). Phase 4 inserts the charge step.
Each saga state maps to one step method, so the charge step is one new state (`CHARGING`)
between `RESERVING` and `CONFIRMING` plus one method; the existing steps don't change.

### 5.2 Compensation: one supplier says no

```mermaid
sequenceDiagram
    autonumber
    participant B as booking-service
    participant S as supplier-service
    participant BDB as booking_db

    B->>S: hold hotel  → HELD
    B->>S: hold coach  → (timeout: outcome UNKNOWN)
    B->>S: hold guide  → 200 REJECTED SOLD_OUT (definitive)
    B->>BDB: TX { guide REJECTED, saga COMPENSATING }
    Note over B: The coach hold is HOLD_REQUESTED, not failed.<br/>It may exist at the supplier, so it must be released too.
    B->>S: release hotel (idempotent)  → RELEASED
    B->>S: release coach (idempotent; supplier answers "nothing to release" or releases it)
    B->>BDB: TX { lines RELEASED, booking FAILED, saga COMPENSATED, outbox BookingFailed }
```

Implemented in Phase 3 ([ADR-0012](adr/0012-compensation-semantics.md)):
- Every line that **may** hold is released: `HOLD_REQUESTED`, `HELD` and `CONFIRMED`. Over-releasing is free
  (idempotent key); under-releasing leaks inventory.
- The booking stays `PENDING` while releases are retried with backoff. It becomes `FAILED`, and `BookingFailed` is
  written to the outbox, in **one** transaction, only when nothing is held any more.
- Triggers and reason codes: `SUPPLIER_REJECTED`, `SUPPLIER_CONFIRM_REFUSED`, `SAGA_DEADLINE_EXCEEDED`.
- After `compensation-max-attempts` the saga is parked in `NEEDS_ATTENTION`; an operator lists parked sagas
  (`GET /api/v1/admin/sagas/needs-attention`) and resumes one (`POST /api/v1/admin/sagas/{id}/retry-compensation`).

### 5.3 Customer cancellation (Phase 5)

```mermaid
sequenceDiagram
    autonumber
    participant C as Customer (via gateway)
    participant B as booking-service
    participant P as payment-service
    participant S as supplier-service
    participant L as ledger-service

    C->>B: POST /bookings/{id}/cancellation {reason}
    B->>B: TX { quote fixed for today, booking CANCELLING, saga COMPLETED → CANCELLING }
    B-->>C: 202 + quote (penalty, refund)
    B->>B: TX { payment REFUND_REQUESTED, outbox RefundPayment(<sagaId>:cancel-refund, refund) }
    par release every line with its original hold key
        B->>S: release <sagaId>:<line1> … <lineN>
    end
    P-->>B: PaymentRefunded
    B->>B: TX { lines RELEASED, booking CANCELLED, saga CANCELLED, outbox BookingCancelled }
    B--)L: BookingCancelled (per-line cost + penalty) → reversing entry, negative supplier obligations
```

- The quote is fixed at request time and stored; refund, event and ledger use the stored numbers.
- `CANCELLED` requires every line released and the payment `REFUNDED`, or still `CAPTURED` when the refund is 0
  (aggregate + DB `CHECK`).
- No deadline; parks in `NEEDS_ATTENTION` after N attempts without progress; the operator retry resumes the
  cancellation. Details: [ADR-0018](adr/0018-customer-cancellation.md).

### 5.4 Saga state machine (technical state, separate from booking status)

```mermaid
stateDiagram-v2
    [*] --> STARTED
    STARTED --> RESERVING
    RESERVING --> CHARGING: all lines HELD
    STARTED --> COMPENSATING: deadline exceeded
    RESERVING --> COMPENSATING: a line REJECTED / deadline exceeded
    CHARGING --> CONFIRMING: PaymentCaptured
    CHARGING --> COMPENSATING: PaymentFailed
    CHARGING --> CHARGING: no reply yet (no deadline while money may move)
    CONFIRMING --> COMPLETED: all lines CONFIRMED
    CONFIRMING --> COMPENSATING: confirm refused / deadline exceeded (adds RefundPayment)
    COMPENSATING --> COMPENSATED: every line RELEASED / REJECTED, refund done
    COMPENSATING --> NEEDS_ATTENTION: compensation retries exhausted (alert a human)
    NEEDS_ATTENTION --> COMPENSATING: operator retry-compensation
    COMPLETED --> CANCELLING: customer cancels (Phase 5)
    CANCELLING --> CANCELLED: every line RELEASED, refund done
    CANCELLING --> NEEDS_ATTENTION: release retries exhausted
    NEEDS_ATTENTION --> CANCELLING: operator retry (cancellation)
    COMPLETED --> [*]
    COMPENSATED --> [*]
    CANCELLED --> [*]
```

### 5.5 How the saga survives crashes

- Every step is **"record intent → call → record outcome"**, each record in its own short DB transaction.
- A step's idempotency key is **deterministic** (`<sagaId>:<lineId>`). Re-running a step after a crash sends the same
  key, and the supplier returns the original result instead of holding twice.
- A **saga recovery worker** picks sagas whose `next_attempt_at` has passed with
  `SELECT ... FOR UPDATE SKIP LOCKED`, so many booking-service instances can share the work without double-processing.
- Supplier holds have a **TTL** (e.g. 15 min). If everything else fails, the supplier expires the hold itself.
  That is the safety net, not the plan.
- Concurrent updates to one booking are rejected by **optimistic locking** (`UPDATE ... WHERE version = ?`): the loser
  re-reads and re-decides. Claiming a saga bumps its version too, which fences off a runner whose lease expired.
- Timeout budget: HTTP read timeout (2 s) × in-call retries (3) is far below the saga lease (30 s), so a slow call
  never outlives its lease.

- A kick that arrives while the same saga is already running on this instance (e.g. a payment reply) is not
  dropped: the runner runs the saga once more when the current run ends. Without that, a run fenced off by the reply
  itself would leave the saga idle until its lease expired.

- `CHARGING` has **no deadline**: while a charge may still succeed, the saga waits instead of compensating
  ([ADR-0014](adr/0014-payment-step-and-unknown-outcomes.md)). A booking is never `CONFIRMED` unpaid nor `FAILED`
  while it holds the customer's money (aggregate + DB `CHECK` constraints).

Full reasoning: [ADR-0001](adr/0001-orchestrated-saga.md), [ADR-0011](adr/0011-saga-execution-and-resilience.md),
[ADR-0012](adr/0012-compensation-semantics.md), [ADR-0014](adr/0014-payment-step-and-unknown-outcomes.md).

---

## 6. Delivery semantics, hop by hop

"Exactly-once" across a network of independent services does not exist as a transport property. What we build is
**effectively-once side effects**: at-least-once delivery plus idempotent processing at every hop.

| Hop | Mechanism | Guarantee |
|---|---|---|
| Client → gateway | JWT validated locally (JWKS), identity headers overwritten, per-customer token bucket | Authenticated, spoof-proof, rate-limited (fails open) |
| Client → booking DB | One ACID transaction; optional `Idempotency-Key` on `POST /bookings`; cancellation is idempotent by state | Exactly-once acceptance |
| Service DB → Kafka | Transactional outbox, Debezium reads the WAL | At-least-once (duplicates possible on connector restart) |
| Debezium → broker | Idempotent producer, `acks=all`, RF 3 / min ISR 2 | No loss of acknowledged writes, no broker-level duplicates |
| Kafka → consumer side effect | `processed_event(event_id)` insert **in the same DB transaction** as the side effect, offset committed after | Effectively-once |
| booking → supplier HTTP | Deterministic idempotency key per step + bounded retries | Effectively-once |
| saga → payment-service | `ChargeCustomer`/`RefundPayment` via the outbox; payment dedupes on the command's idempotency key (+ fingerprint) | Effectively-once |
| payment → PSP | Idempotency key forwarded to the PSP; unknown outcome → status lookup by key before any new call | Effectively-once (no double charge) |
| payment/booking events → ledger | Journal entry `source_key` unique (business fact), `ON CONFLICT DO NOTHING` | Effectively-once postings |
| notification → SMTP | Dispatcher lease → send → mark SENT; `Message-ID` = notification id | At-least-once, recognisable duplicates |
| Failing / poison message | Non-blocking retry topics (1 s, 10 s, 60 s) → DLT → `dead_letter` table → replay API | Nothing dropped silently |

**Where Kafka's own exactly-once is used:** idempotent producers everywhere and `isolation.level=read_committed` on
consumers. Kafka transactions only help where a component *reads from Kafka and writes to Kafka* with no database in
between; the DLT replay reads from a table, so it is publish-then-mark and relies on idempotent consumers
([ADR-0013](adr/0013-consumer-retries-dlt-and-replay.md)). Kafka Connect's exactly-once source support (KIP-618) is
**not enabled**: it would only remove duplicates after a Connect crash, which consumers already absorb, and it
needs a transactional Connect setup. Correctness never depends on it. See [ADR-0009](adr/0009-delivery-semantics.md).

---

## 7. Failure matrix

| Failure | What happens | Why nothing is lost or duplicated |
|---|---|---|
| booking-service crashes **after** commit, before event published | Debezium publishes the outbox row from the WAL when it next reads it | Event was committed atomically with the state change (G2) |
| booking-service crashes **mid-step** (hold sent, result not stored) | Line stays `HOLD_REQUESTED`; recovery worker re-runs the step with the same key | Supplier dedupes by key and returns the existing hold (G3) |
| Supplier **timeout** / response lost | Treated as *unknown*, never as failure. Retried with the same key; if retries run out, compensated with a release | A timeout never becomes a phantom booking (G1) |
| Supplier **down** (circuit open) | Fail fast; saga backs off and retries within its deadline, then compensates | Holds released, customer gets `BookingFailed: SUPPLIER_UNAVAILABLE` |
| Two customers race for the **last room** | Optimistic lock on the inventory row: one wins, the other retries and gets `SOLD_OUT` | No overbooking |
| **1 Kafka broker** dies | Partitions fail over to in-sync replicas; producers and consumers continue | RF 3 / min ISR 2: every acked write is on ≥ 2 brokers |
| **2 Kafka brokers** die | Writes are refused (`NotEnoughReplicas`); outbox rows wait in Postgres | Durability over availability (a deliberate CP choice). Publishing resumes automatically |
| **Debezium/Connect** down | WAL accumulates behind the replication slot; resumes from the last committed LSN | At-least-once; duplicates absorbed by idempotent consumers. `max_slot_wal_keep_size` caps disk use |
| Consumer crashes after side effect, before offset commit | Message redelivered | `processed_event` insert was in the same TX as the side effect, so the duplicate is skipped |
| **Poison message** (undecodable) | Skips retries, goes straight to the DLT and the `dead_letter` table with its exact bytes | Inspected, replayed or discarded via the admin API; never silently dropped |
| **Transient consumer failure** (e.g. unknown recipient) | Moves to retry topics (1 s, 10 s, 60 s) while the partition keeps flowing; then DLT | Replayed after the fix; other bookings are never blocked |
| **Compensation cannot finish** (supplier keeps failing releases) | Retried with backoff, then saga parked in `NEEDS_ATTENTION`; booking stays `PENDING` | Never reported `FAILED` while a room may be held (G1); operator resumes with one idempotent call |
| PSP **timeout / lost response** on charge | Payment stays `PENDING` with `last_error`; next attempt asks the PSP by idempotency key, charges only if the PSP never saw it | No double charge, no false decline (G3); tested with a PSP that charges and then loses the response |
| PSP **outage** | Payments wait in `PENDING` with backoff, listed by `GET /payments/unresolved`; saga waits in `CHARGING` | Nobody is declined because the PSP was down |
| payment-service **crashes** between commit and PSP call | Recovery poller finds the due `PENDING` row and processes it under a lease | The command was recorded before it was acknowledged |
| A code path writes an **unbalanced or modified** journal entry | Deferred trigger fails the commit; `UPDATE`/`DELETE` rejected by append-only triggers | The books cannot be corrupted, only appended to |
| Ledger and payment side **disagree** on a day | Daily reconciliation stores `MISSING_IN_LEDGER` / `MISSING_IN_PAYMENTS` / `AMOUNT_MISMATCH` and publishes `ReconciliationCompleted` | Found within a day, per PSP reference; an unreachable report fails the run instead of claiming "balanced" |
| **Redis** down | Rate limiter fails open (250 ms timeouts); gateway stays ready | Throttling paused, API keeps working ([ADR-0017](adr/0017-rate-limiting.md)) |
| **Keycloak** down | Existing tokens keep validating (cached JWKS, local checks); only new logins fail | No per-request dependency on the IdP |
| Client sends a forged `X-Customer-Id` | Gateway removes it and sets the one from the validated token | Identity cannot be spoofed through the edge |
| **SMTP** down / slow | Bounded JavaMail timeouts; notification retried with backoff, then `FAILED` (alertable); service stays ready | The e-mail is late, never lost silently |
| Cancellation release keeps failing | Saga retries, then `NEEDS_ATTENTION`; booking stays `CANCELLING`, refund still completes | Never `CANCELLED` while a line may be held; operator resumes as a cancellation |
| Cancellation arrives at the ledger **after the payout** | Negative obligation set off against the supplier's next payout | No rewrite of paid history; the books still balance |
| Postgres down | Service readiness fails → gateway returns 503; nothing is acknowledged that wasn't persisted | RPO 0 for acknowledged requests |

Phase 7 scripts the rows that need a running platform as chaos experiments (`load-tests/chaos/run-experiment.sh`:
service, broker and Connect kills, a frozen Postgres, flaky suppliers and PSP). Each one ends with the invariant
checker. The other rows are covered by the integration tests of Phases 3–6
([report](performance-and-chaos.md#chaos-experiments)).

---

## 8. Scaling model

- **Stateless services**: scale horizontally; all state is in Postgres/Kafka/Redis.
- **Kafka partitions = unit of consumer parallelism**: 12 partitions per business topic → up to 12 consumers per group.
  Key = `bookingId` gives per-booking ordering, which is all the saga needs.
- **Saga workers** coordinate through the database (`FOR UPDATE SKIP LOCKED`), so there is no leader election to run.
- **Virtual threads** (Java 21) make the many blocking supplier calls cheap without reactive code in the business logic.
  The gateway is reactive (Netty) because a pure I/O proxy is the textbook case for it.
- **Bulkheads** per supplier type, so a slow coach operator cannot exhaust the threads used for hotels.
- **On Kubernetes** (Phase 8, [ADR-0021](adr/0021-kubernetes-deployment-and-ci-cd.md)), booking, payment and the
  gateway scale on CPU (HPA, slow scale-in, because each scale event rebalances partitions). Disruption budgets and
  `maxUnavailable: 0` keep capacity during node drains and rollouts. A busy service's database moves to its own
  CloudNativePG cluster by changing one URL.

---

## 9. Observability (Phase 6, [ADR-0019](adr/0019-observability.md))

```mermaid
flowchart LR
    subgraph Services["services (Micrometer Observation + OTel bridge, libs/observability)"]
        GW[api-gateway] --> BK[booking]
        BK --> SUP[supplier]
        BK -. "outbox row: traceparent" .-> DBZ[Debezium]
        DBZ -. "Kafka header: traceparent" .-> PAY[payment]
        PAY -. "outbox → header" .-> BK
        PAY -. "outbox → header" .-> LED[ledger]
        BK -. "outbox → header" .-> NOT[notification]
    end
    Services -- "OTLP/HTTP spans" --> COL[OTel Collector<br/>tail sampling]
    COL --> TEMPO[Tempo]
    TEMPO -- "service graph,<br/>span metrics" --> PROM[Prometheus<br/>exemplars + alert rules]
    PROM -- "scrape /actuator/prometheus" --> Services
    GRAF[Grafana] --> PROM
    GRAF --> TEMPO
```

- **Traces.** One trace follows a booking through every service:
  - **Across the outbox:** `OutboxWriter` stores the current W3C `traceparent`/`tracestate` in the outbox row.
    Debezium copies them into Kafka headers, and Spring Kafka's listener observation continues the trace.
  - **Across threads:** the saga executor, the parallel supplier-call pool and Boot's `@Async` executor carry the
    context.
  - **Spans:** `saga run` → `saga reserving` → `http put /api/v1/holds/{holdKey}` …, `psp charge`,
    `send booking_confirmed`. The ids (booking, saga, idempotency key, correlation id) are span attributes.
  - **Sampling:** services sample 100%; the collector keeps every error trace, every trace slower than 1 s, and a
    configurable share of the rest.
- **Metrics.** Prometheus format, with common tags `application` and `env`, histogram buckets and exemplars.

  | Area | Metrics |
  |---|---|
  | Saga | `tourledger_saga_step_seconds{step,result}`, `tourledger_saga_outcomes_total{outcome,reason}`, `tourledger_saga_duration_seconds{outcome}` (SLO buckets), `tourledger_sagas{status}`, `tourledger_sagas_oldest_pending_age_seconds`, `tourledger_sagas_overdue_seconds` |
  | Payments | `tourledger_psp_calls_seconds{operation,outcome}`, `tourledger_payments_pending{kind}`, `tourledger_payments_pending_oldest_age_seconds{kind}` |
  | Ledger | `tourledger_ledger_events_total{event,result}`, `tourledger_ledger_reconciliation_discrepancies`, `tourledger_ledger_reconciliation_age_seconds` |
  | Notifications | `tourledger_notifications_send_seconds{type,outcome}`, `tourledger_notifications{status}`, `tourledger_notifications_pending_oldest_age_seconds` |
  | Messaging (all consumers) | `tourledger_dead_letters_parked`, `spring_kafka_listener_seconds`, `spring_kafka_template_seconds` |
  | Gateway | `tourledger_gateway_rate_limiter_redis_up` (fail-open limiter actually on?) |
  | Platform | `http_server_requests_seconds`, `http_client_requests_seconds` (supplier calls by URI template), JVM, Hikari, Resilience4j |

  Counters count committed facts only. State gauges are read from the tables, so they survive restarts and are equal
  on every replica (aggregate with `max`).
- **Logs.** Every line carries `[traceId,spanId,correlationId]`. The gateway's `X-Correlation-Id` is also the span
  attribute `correlation.id`.
- **Alerts** (`infra/observability/prometheus/alerts.yml`) are on symptoms:
  - **Page:** NEEDS_ATTENTION sagas, a customer waiting more than 5 min, stalled saga runners, a payment with an
    unknown outcome for more than 5 min, reconciliation discrepancies, a service down, 5xx above 5%.
  - **Ticket:** parked dead letters, failed notifications, reconciliation not run, the booking SLO burning, rate
    limiting off (gateway's Redis unreachable, fail open).
- **Grafana** ("TourLedger – Overview") answers the on-call questions top-down:
  - are customers and money OK (six stat tiles);
  - bookings: outcomes, request→answer p50/p95/p99, step latency, supplier calls;
  - payments: PSP outcomes and latency, pending money;
  - ledger, notifications, Kafka;
  - HTTP.

  Latency panels show exemplars that open the trace. Tempo's service map is built from the spans.

---

## 10. Repository layout

```
TourLedger/
├── compose.yaml                 # local platform: docker compose up -d
├── pom.xml                      # Maven parent (Java 21, Spring Boot 3.5, Spring Cloud 2025.0)
├── libs/
│   ├── shared-kernel/           # Money, WorkingDayCalendar (zero dependencies)
│   ├── event-schemas/           # Avro schemas = the event catalogue as code
│   ├── messaging/               # outbox writer (+ trace context), idempotency, dead letters + replay
│   └── observability/           # telemetry conventions: tracing/metrics defaults, correlation id, context propagation
├── services/
│   ├── api-gateway/
│   ├── booking-service/         # domain / application(ports, services, saga) / adapter(in, out)
│   ├── supplier-service/
│   ├── payment-service/
│   ├── ledger-service/
│   └── notification-service/
├── tools/
│   └── invariant-checker/       # Phase 7: audits all databases after a run (15 safety/liveness invariants)
├── load-tests/                  # Phase 7: k6 scenarios, chaos experiments, laptop sizing (lean.env)
├── deploy/
│   ├── helm/                    # Phase 8: generic service chart + umbrella (six services, PrometheusRule)
│   └── k8s/platform/            # Phase 8: CloudNativePG, Strimzi Kafka/topics/Debezium, Schema Registry, Redis, Keycloak
├── .github/                     # Phase 8: CI (test, validate manifests, images), load-and-chaos workflow, Dependabot
├── infra/
│   ├── docker/                  # image recipes (layered Spring Boot services, plain tools)
│   ├── kafka/create-topics.sh
│   ├── postgres/init/           # one database + role per service
│   ├── debezium/                # outbox connector configs + registration script
│   ├── keycloak/                # realm import (roles, demo users, API audience)
│   └── observability/           # OTel Collector, Tempo, Prometheus (+ alert rules), Grafana provisioning + dashboard
└── docs/
    ├── architecture.md          # this file
    ├── domain-model.md
    ├── event-catalogue.md
    ├── performance-and-chaos.md # Phase 7 results report
    └── adr/                     # architecture decision records
```

## 11. Roadmap

| Phase | Scope | Status |
|---|---|---|
| 1 | Architecture, domain model, event catalogue, repo skeleton, local infra | ✅ |
| 2 | booking-service + supplier-service, saga happy path | ✅ |
| 3 | Compensation, outbox + Debezium, idempotent consumers, retries, DLT + replay (notification-service consumer) | ✅ |
| 4 | payment-service + ledger-service, saga CHARGING step, double-entry, reconciliation, payouts | ✅ |
| 5 | Gateway (Keycloak JWT, identity headers, Redis rate limiting, correlation id), customer cancellations, SMTP e-mail | ✅ |
| 6 | OpenTelemetry traces across the outbox, business metrics, Prometheus alerts, Grafana + Tempo | ✅ |
| 7 | k6 load tests, chaos tests, invariant checker, results report (full-size numbers pending a bigger machine) | ✅ |
| 8 | Kubernetes + Helm, operators (CloudNativePG, Strimzi), NetworkPolicies, GitHub Actions CI/CD ([ADR-0021](adr/0021-kubernetes-deployment-and-ci-cd.md)) | ✅ |
