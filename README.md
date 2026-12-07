# TourLedger: Zero-Loss Booking & Payments Core

[![CI](https://github.com/Shrishkd/TourLedger/actions/workflows/ci.yml/badge.svg)](https://github.com/Shrishkd/TourLedger/actions/workflows/ci.yml)

A group-tour booking and payments backend where **a booking reserves many suppliers at once and must fully succeed or
be fully compensated**, and every cent is recorded in a **double-entry ledger**. It is built to show (and prove under
load and chaos) distributed-systems fundamentals: sagas, the transactional outbox, CDC, idempotency, schema evolution,
resilience and observability.

> **Status: all 8 phases built.** The booking saga holds suppliers, **charges the customer** through payment-service
> (async Kafka commands, a simulated PSP with fault injection, unknown outcomes resolved by status lookup, never by
> charging twice), confirms, or compensates and **refunds**. Customers can **cancel** a confirmed booking: the quote
> is fixed on supplier working-day deadlines, the customer gets a partial refund, every supplier line is released and
> the ledger books the reversal. Every cent lands in an **append-only double-entry ledger** whose balance is enforced
> by the database and reconciled daily. Everything sits behind an **API gateway** that validates **Keycloak JWTs**,
> forwards a spoof-proof identity, rate-limits per customer in **Redis**, and customers get real **e-mail**
> (Mailpit locally). **One OpenTelemetry trace follows a booking through all six services, across the outbox and
> Kafka**. Business metrics, exemplars, symptom-based alerts and a Grafana dashboard answer "are customers and money
> OK?". Every service runs as a container; k6 load tests and seven scripted chaos experiments end with an
> **invariant checker** that audits all five databases (no lost or duplicated booking, charge, hold, ledger entry or
> e-mail). Results, including what is still to be measured: [performance and chaos report](docs/performance-and-chaos.md).
> It ships as **one Helm chart per service** (NetworkPolicies, autoscaling, disruption budgets, ServiceMonitors) on an
> **operator-managed platform** (CloudNativePG, Strimzi KRaft + Debezium), and **GitHub Actions** tests every change
> against real Postgres and Kafka, validates every manifest and publishes scanned images with SBOM and provenance.
> See the [roadmap](#roadmap).

## Guarantees

| | Guarantee | How |
|---|---|---|
| **G1** | No partial bookings | Orchestrated saga + compensations; aggregate refuses to fail while a supplier may hold inventory |
| **G2** | No lost events | Transactional outbox → Debezium CDC → Kafka (RF 3, min ISR 2, acks=all) |
| **G3** | No double charges / double effects | Idempotency keys on every hop + processed-event tables |
| **G4** | Money always balances | Double-entry journal + daily reconciliation |

## Architecture

```mermaid
flowchart LR
    client([Client]) -->|JWT| gw[api-gateway]
    gw --> bs[booking-service<br/>saga orchestrator]
    gw --> ps[payment-service]
    gw --> ls[ledger-service]
    bs -->|HTTP + circuit breaker| ss[supplier-service]
    bs & ps & ls -->|outbox| dbz[Debezium]
    dbz --> k{{Kafka x3 KRaft}}
    k --> ps & bs & ls & ns[notification-service]
```

Full design: **[docs/architecture.md](docs/architecture.md)**, with sequence diagrams, the failure matrix and
delivery semantics per hop.

| Doc | What's inside |
|---|---|
| [Architecture](docs/architecture.md) | Context, services, saga flows, failure matrix, scaling, observability |
| [Domain model](docs/domain-model.md) | Aggregates, state machines, invariants, working-day cancellation rules, chart of accounts |
| [Event catalogue](docs/event-catalogue.md) | Topics, messages, envelope, outbox table, schema evolution rules |
| [ADRs](docs/adr/README.md) | 21 decisions with alternatives and trade-offs |
| [Deploying to Kubernetes](deploy/README.md) | Operators, secrets, install order, upgrades, known gaps |
| [Performance and chaos report](docs/performance-and-chaos.md) | Targets, method, invariants, measured results, findings, how to reproduce |

## Tech stack

Java 21 (virtual threads) · Spring Boot 3.5 · Spring Cloud Gateway 2025.0 · Apache Kafka 4.3 (KRaft) · Debezium 3.7 ·
Confluent Schema Registry + Avro · PostgreSQL 17 (DB per service) · Redis 8 · Flyway · Resilience4j ·
OpenTelemetry · Prometheus · Grafana · Tempo · Docker Compose · Kubernetes + Helm · GitHub Actions ·
JUnit 5 · ArchUnit · Testcontainers · k6

## Quick start

Prerequisites: Docker Desktop (≈ 6 GB RAM for Docker), JDK 21 (or no JDK at all; see below).

```bash
# 1. Start the platform (Kafka x3, Schema Registry, Kafka Connect/Debezium, Postgres, Redis, Keycloak, Mailpit, Kafka UI)
docker compose up -d

# 2. Watch it become healthy (kafka-init exits 0 after creating topics)
docker compose ps

# 3. Build and run all tests
./mvnw verify                 # Windows: mvnw.cmd verify
```

No JDK installed? Build inside a container:

```bash
docker run --rm -v "$PWD":/workspace -w /workspace maven:3.9-eclipse-temurin-21 mvn -B verify
```

| Endpoint | URL |
|---|---|
| Kafka UI (topics, schemas, connectors) | http://localhost:8090 |
| Schema Registry | http://localhost:8081 |
| Kafka Connect REST | http://localhost:8083 |
| Kafka bootstrap (from host) | `localhost:19092,localhost:29092,localhost:39092` |
| Postgres | `localhost:5432` (`booking/booking` → `booking_db`, ...) |
| Keycloak (admin `admin/admin`, realm `tourledger`) | http://localhost:8180 |
| Mailpit (inbox for every e-mail the platform sends) | http://localhost:8025 |
| API gateway (the only public entry point, from Phase 5) | http://localhost:8080 |
| Grafana (`--profile observability`, dashboard "TourLedger – Overview") | http://localhost:3000 |
| Prometheus (alerts at `/alerts`) | http://localhost:9090 |

Stop with `docker compose down` (add `-v` to wipe the database volume).

### Try the booking saga (Phase 2)

Since Phase 4 the saga charges the customer through Kafka, so start the full platform (`docker compose up -d`),
register the outbox connectors (see Phase 3 below) and run payment-service too:

```bash
./mvnw -pl services/supplier-service -am spring-boot:run      # :8102, seeds 2027 inventory
./mvnw -pl services/payment-service  -am spring-boot:run      # :8103, simulated PSP
./mvnw -pl services/booking-service  -am spring-boot:run      # :8101, seeds demo tour EU-CLASSIC-27
```

```bash
# Book the demo tour: hotel + coach in Paris (FR), guide in Brussels (BE). 202 Accepted + Location.
curl -i -X POST localhost:8101/api/v1/bookings   -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-order-0001' -d '{
  "tourId": "7f3c0000-0000-4000-8000-000000000001", "customerId": "agency-42", "paymentMethodToken": "tok_visa",
  "lines": [
    {"segmentId": "7f3c0000-0000-4000-8000-0000000000a1", "supplierType": "HOTEL", "supplierId": "HTL-PAR-001",
     "productCode": "DBL-STD", "serviceDate": "2027-05-03", "quantity": 20,
     "unitCost": {"amount": "100.00", "currency": "EUR"}, "unitSellPrice": {"amount": "130.00", "currency": "EUR"},
     "cancellationPolicy": {"freeCancellationWorkingDays": 3, "penaltyPercentAfterDeadline": 50}},
    {"segmentId": "7f3c0000-0000-4000-8000-0000000000a1", "supplierType": "COACH", "supplierId": "BUS-FR-42",
     "productCode": "COACH-49", "serviceDate": "2027-05-04", "quantity": 1,
     "unitCost": {"amount": "800.00", "currency": "EUR"}, "unitSellPrice": {"amount": "1000.00", "currency": "EUR"},
     "cancellationPolicy": {"freeCancellationWorkingDays": 1, "penaltyPercentAfterDeadline": 100}},
    {"segmentId": "7f3c0000-0000-4000-8000-0000000000b1", "supplierType": "GUIDE", "supplierId": "GDE-BRU-7",
     "productCode": "FULL-DAY-EN", "serviceDate": "2027-05-07", "quantity": 1,
     "unitCost": {"amount": "250.00", "currency": "EUR"}, "unitSellPrice": {"amount": "300.00", "currency": "EUR"},
     "cancellationPolicy": {"freeCancellationWorkingDays": 2, "penaltyPercentAfterDeadline": 100}}]}'

curl localhost:8101/api/v1/bookings/{id}                                         # PENDING → CONFIRMED, saga + payment
curl 'localhost:8101/api/v1/bookings/{id}/cancellation-quote?date=2027-04-30'    # penalties on supplier working days

# Make suppliers misbehave and watch the saga retry with the same keys (see "saga.lastError"):
curl -X PUT localhost:8102/api/v1/admin/simulation -H 'Content-Type: application/json'   -d '{"defaults": {"minLatencyMs": 20, "maxLatencyMs": 80, "errorRate": 0.5, "timeoutRate": 0.1, "lostResponseRate": 0.1}}'
```

Swagger UI: http://localhost:8101/swagger-ui.html (booking) and http://localhost:8102/swagger-ui.html (supplier).
Circuit breakers: http://localhost:8101/actuator/circuitbreakers.

### Try compensation, the outbox and dead letters (Phase 3)

Needs the full platform: `docker compose up -d` (Kafka, Schema Registry, Connect, Postgres).

```bash
# 1. Start booking-service once first: its Flyway migration creates the outbox table + publication Debezium needs.
./mvnw -pl services/supplier-service     -am spring-boot:run   # :8102
./mvnw -pl services/booking-service      -am spring-boot:run   # :8101
./mvnw -pl services/notification-service -am spring-boot:run   # :8105, consumes tourledger.booking.events

# 2. Register the outbox connector (idempotent PUT; re-run after changing the JSON)
./infra/debezium/register-connectors.sh                          # Windows: run it from Git Bash
curl localhost:8083/connectors/booking-outbox/status

# 3. Book (same request as above). Kafka UI → topic tourledger.booking.events shows BookingRequested and
#    BookingConfirmed keyed by bookingId; notification-service logs the e-mails it "sends".
curl 'localhost:8105/api/v1/notifications?bookingId={id}'

# 4. Compensation: book again with the guide's "productCode": "NO-SUCH-TOUR" → supplier rejects it
#    (PRODUCT_NOT_AVAILABLE) → hotel + coach RELEASED → booking FAILED, BookingFailed on Kafka.
#    With "errorRate": 0.9 in the simulation, releases keep failing and the saga is eventually parked:
curl localhost:8101/api/v1/admin/sagas/needs-attention              # sagas whose releases kept failing
curl -X POST localhost:8101/api/v1/admin/sagas/{sagaId}/retry-compensation

# 5. Dead letters: book with "customerId": "agency-99" (no contact) → retried 1 s / 10 s / 60 s → parked
curl localhost:8105/api/v1/admin/dead-letters
curl -X PUT localhost:8105/api/v1/admin/contacts/agency-99 -H 'Content-Type: application/json' -d '{"email": "ops@example.com"}'
curl -X POST localhost:8105/api/v1/admin/dead-letters/{id}/replay   # 409 if replayed twice
```

### Try payments and the ledger (Phase 4)

```bash
./mvnw -pl services/payment-service -am spring-boot:run   # :8103, consumes tourledger.payment.commands
./mvnw -pl services/ledger-service  -am spring-boot:run   # :8104, consumes booking + payment events
./infra/debezium/register-connectors.sh                    # now also payment-outbox and ledger-outbox

# Book as above. The saga goes RESERVING → CHARGING → CONFIRMING → COMPLETED; the booking shows payment CAPTURED.
curl 'localhost:8103/api/v1/payments?bookingId={id}'
curl 'localhost:8104/api/v1/journal-entries?bookingId={id}'   # PaymentCaptured + BookingConfirmed entries
curl localhost:8104/api/v1/accounts                            # balances per account; trial balance is always 0
curl localhost:8104/api/v1/payables                            # what is owed to which supplier

# Declined card: "paymentMethodToken": "tok_decline_insufficient_funds" → holds released, booking FAILED
# (reason PAYMENT_DECLINED). A supplier refusing to confirm after capture → RefundPayment → PaymentRefunded.

# The double-charge trap: the PSP charges, then the response is lost. Payment stays PENDING, the next attempt
# looks the charge up by idempotency key: one charge, one PaymentCaptured.
curl -X PUT localhost:8103/api/v1/admin/psp-simulation -H 'Content-Type: application/json' \
     -d '{"errorRate": 0.3, "lostResponseRate": 0.5, "latency": "PT0.2S"}'
curl 'localhost:8103/api/v1/payments/unresolved?olderThan=PT10S'   # what an on-call engineer watches

# Supplier payouts, value-dated on the supplier's working day (25 Dec 2026 is a French holiday → 28 Dec)
curl -X POST 'localhost:8104/api/v1/payouts/run?date=2026-12-25'
# Reconcile a UTC day: ledger cash movements vs payment-service's settlement report, by PSP reference
curl -X POST "localhost:8104/api/v1/reconciliations?date=$(date -u +%F)"
```

### Try the gateway, security and cancellations (Phase 5)

```bash
./mvnw -pl services/api-gateway -am spring-boot:run           # :8080, needs Keycloak + Redis from compose
NOTIFICATION_EMAIL_TRANSPORT=smtp ./mvnw -pl services/notification-service -am spring-boot:run   # :8105 → Mailpit

# Log in (demo users: agency-42/agency-42, agency-7/agency-7, ops-alice/ops-alice). Direct password grant is
# enabled on the demo client ONLY for curl; a front end uses the authorization code flow with PKCE.
TOKEN=$(curl -s localhost:8180/realms/tourledger/protocol/openid-connect/token \
  -d grant_type=password -d client_id=tourledger-demo -d username=agency-42 -d password=agency-42 | jq -r .access_token)

curl -i localhost:8080/api/v1/bookings                                      # 401: no token
curl -H "Authorization: Bearer $TOKEN" localhost:8080/api/v1/bookings       # only agency-42's bookings
curl -H "Authorization: Bearer $TOKEN" -H 'X-Customer-Id: agency-7' localhost:8080/api/v1/bookings   # header ignored
curl -i -H "Authorization: Bearer $TOKEN" localhost:8080/api/v1/ledger/accounts                     # 403: ops only

# Book through the gateway (same body as above, with "Authorization: Bearer $TOKEN"), wait for CONFIRMED, then cancel:
curl -i -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
     localhost:8080/api/v1/bookings/{id}/cancellation -d '{"reason": "change of plans"}'   # 202 + fixed quote
curl -H "Authorization: Bearer $TOKEN" localhost:8080/api/v1/bookings/{id}   # CANCELLING → CANCELLED, payment REFUNDED
# Ledger (ops token): BookingCancelled reverses refunded revenue and released supplier costs
# E-mails ("received", "confirmed", "cancelled"): http://localhost:8025

# Rate limiting: booking writes allow a burst of 10, then 2/s per customer → HTTP 429 with X-RateLimit-* headers
for i in $(seq 1 15); do curl -s -o /dev/null -w '%{http_code} ' -X POST -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' localhost:8080/api/v1/bookings -d '{}'; done; echo
```

Services still listen on their own ports for local debugging; behind the gateway they trust `X-Customer-Id` /
`X-User-Roles` (in Kubernetes a NetworkPolicy makes the gateway their only caller, Phase 8).

### Try the observability stack (Phase 6)

```bash
# OTel Collector + Tempo + Prometheus + Grafana (~1.5 GB). Services export traces to localhost:4318 by default.
docker compose --profile observability up -d

# Run the services on the host as before. Save the Phase 2 booking body (the JSON after -d) as booking.json, then
# book through the gateway with your own trace id and correlation id:
TRACE=$(openssl rand -hex 16)
curl -s -X POST localhost:8080/api/v1/bookings -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -H "traceparent: 00-$TRACE-$(openssl rand -hex 8)-01" -H 'X-Correlation-Id: ticket-4711' -d @booking.json
echo "Grafana → Explore → Tempo → TraceQL:  { trace:id = \"$TRACE\" }   or   { span.correlation.id = \"ticket-4711\" }"
# The trace: gateway → booking request → saga run → supplier holds → ChargeCustomer (outbox → Debezium → Kafka)
#   → payment listener → psp charge → PaymentCaptured → booking listener → confirm → BookingConfirmed → ledger, notification.

# Metrics: http://localhost:3000 → TourLedger → "TourLedger – Overview". Click an exemplar dot on a latency panel to
# open that request's trace. Alert rules: http://localhost:9090/alerts. Raw metrics of a service:
curl -s localhost:8101/actuator/prometheus | grep '^tourledger_'
# Make the PSP flaky (PUT /api/v1/admin/psp-simulation) and watch tourledger_psp_calls{outcome="unknown"} and the
# "Oldest unknown payment" tile; park a saga and watch SagaNeedsAttention fire.
```

Production sampling is a collector setting, not a code change: `TRACE_SAMPLE_PERCENT=10 docker compose ...` keeps
every error and slow trace plus 10% of the rest.

The whole outbox path can also be checked without compose, against a real Debezium in Testcontainers
(~2.5 GB of Docker memory):

```bash
./mvnw -Pe2e -pl services/booking-service -am verify    # runs OutboxDebeziumE2E on top of the normal tests
```

### Run the load and chaos tests (Phase 7)

Needs Docker with about 6 GB that the host can keep in RAM. Details: [load-tests/README.md](load-tests/README.md).

```bash
./mvnw -DskipTests package                                         # the images are built from these jars
docker compose --env-file load-tests/lean.env --profile apps --profile tools build
docker compose --env-file load-tests/lean.env --profile apps up -d   booking-service supplier-service payment-service ledger-service notification-service debezium-init

./load-tests/run-load.sh accept 1000 60s     # p99 accept latency < 150 ms at 1,000 bookings/s, then the invariants
./load-tests/run-load.sh saga 50 3m          # p99 request → CONFIRMED < 2 s with suppliers at 50–200 ms
./load-tests/chaos/run-all.sh 30 3m          # kill services, a broker, Debezium; freeze Postgres; flaky suppliers/PSP

docker compose --profile tools run --rm invariant-checker           # audit every booking in the databases
```

### Deploy to Kubernetes (Phase 8)

Full guide: [deploy/README.md](deploy/README.md). CI publishes `ghcr.io/<owner>/tourledger-<service>:<sha>` on main.

```bash
./deploy/k8s/platform/create-secrets.sh                 # random passwords as Secrets; nothing secret in Git
kubectl apply -k deploy/k8s/platform                    # CloudNativePG, Strimzi Kafka + Debezium, Schema Registry, Redis, Keycloak
helm dependency build deploy/helm/tourledger
helm upgrade --install tourledger deploy/helm/tourledger -n tourledger \
  --set global.imageRegistry=ghcr.io/<owner> --set global.imageTag=<sha>
```

The full-size load and chaos numbers come from the manual **Load and chaos** workflow
(`.github/workflows/load-test.yml`) on a runner with enough memory.

## Repository layout

```
libs/shared-kernel      Money, WorkingDayCalendar (no dependencies)
libs/event-schemas      Avro schemas = event catalogue as code (+ convention tests)
libs/messaging          outbox writer (+ trace context), idempotent consumer, dead-letter store, replay + admin API
libs/observability      telemetry conventions: tracing/metrics defaults, correlation id, context propagation, DB gauges
services/*              six Spring Boot services, hexagonal packages (domain / application / adapter)
tools/invariant-checker audits all databases after a run: 15 safety/liveness invariants (plain JDBC, unit-tested)
load-tests/             k6 scenarios, chaos experiments, laptop sizing (lean.env)
infra/                  image recipes, topic script, Postgres init, Debezium connectors, Keycloak realm, observability configs
deploy/helm             generic service chart + umbrella chart (six services, alert rules)
deploy/k8s/platform     operator resources: CloudNativePG, Strimzi Kafka/topics/Debezium, Schema Registry, Redis, Keycloak
.github/                CI (build, test, manifest validation, images), manual load-and-chaos workflow, Dependabot
docs/                   architecture, domain model, event catalogue, ADRs
```

## What Phase 1 delivers

- **Domain model, implemented and tested**: `Tour`, `Booking` aggregate with line and booking state machines
  (no-partial-booking invariant), cancellation policies on **supplier-country working days**, exact `Money`.
- **Event catalogue as code**: 11 Avro messages + shared types, with `SchemaConventionsTest` enforcing evolution rules.
- **Architecture rules as tests**: ArchUnit keeps the domain free of Spring, persistence and Kafka.
- **Local platform**: 3-broker KRaft Kafka (RF 3 / min ISR 2), Schema Registry (FULL_TRANSITIVE), Debezium Connect,
  Postgres with logical replication and one database + role per service, Redis, Kafka UI.
- **Service skeletons** for all six services with health probes and smoke tests.

## What Phase 2 delivers

- **supplier-service**: inventory per product/day with optimistic locking + DB `CHECK` (no overbooking, proven by a
  40-thread race test), idempotent holds keyed by the caller (`PUT /holds/{key}`, body fingerprint, 422 on key
  reuse), hold TTL + expiry sweeper, release tombstones, and **fault injection** (latency, errors, timeouts,
  lost responses) per supplier type at runtime.
- **booking-service**: tours and bookings REST API (202 Accepted + `Idempotency-Key`), and the **saga happy path**:
  parallel holds on virtual threads, then confirms, persisted step by step
  (intent → call → outcome) with leases, `SKIP LOCKED` recovery and version fencing
  ([ADR-0011](docs/adr/0011-saga-execution-and-resilience.md)).
- **Unknown ≠ failure**: timeouts/5xx/open circuit leave the line `HOLD_REQUESTED` and are retried with the same key;
  definitive rejections move the saga to `COMPENSATING` (executed since Phase 3; hold TTL is the safety net).
- **Resilience4j** retry → circuit breaker → bulkhead per supplier type; RFC 9457 problem details; OpenAPI.
- **Plain JDBC** with explicit SQL ([ADR-0010](docs/adr/0010-plain-jdbc-over-jpa.md)); Flyway migrations + demo seeds.
- **Tests**: Testcontainers Postgres for both services, WireMock-driven saga ITs for 503 storms, timeouts (lost
  responses), rejections and refused confirms, working-day cancellation quotes.

## What Phase 3 delivers

- **Compensation** ([ADR-0012](docs/adr/0012-compensation-semantics.md)): every line that *may* hold
  (`HOLD_REQUESTED`, `HELD`, `CONFIRMED`) is released in parallel; unknown release outcomes are retried with backoff;
  the booking becomes `FAILED` only when nothing is held, in the same transaction as the `BookingFailed` outbox row.
  Triggers: supplier rejection, refused confirmation, saga deadline. Exhausted retries park the saga in
  `NEEDS_ATTENTION` with an operator retry endpoint.
- **Transactional outbox + Debezium** ([ADR-0002](docs/adr/0002-transactional-outbox-with-debezium.md)): Avro bytes
  serialised in the service and inserted with `Propagation.MANDATORY` (cannot be called outside the business
  transaction); Flyway owns the publication and grant; EventRouter routes by the `topic` column, keyed by bookingId;
  7-day retention job. Proven end to end against real Debezium by `OutboxDebeziumE2E`.
- **`libs/messaging`**, shared by every consumer ([ADR-0013](docs/adr/0013-consumer-retries-dlt-and-replay.md)):
  idempotent consumer (`processed_event` in the side effect's transaction), `dead_letter` table that keeps the exact
  failing bytes and headers, replay to the source topic (`tourledger-replay-of` header) and an admin API.
- **notification-service** consumes `tourledger.booking.events` with **non-blocking retry topics**
  (`…notification-service.retry-0..2` → `.dlt`), poison messages straight to the DLT, and an outbox-style dispatcher
  (send outside the transaction, bounded attempts).
- **Tests**: compensation ITs (rejection, refused confirm, 7 × 503 on release, parked → operator retry), outbox
  events decoded from the table, consumer ITs on real Kafka (duplicate delivery, poison message, retry → DLT → fix →
  replay → sent, double replay → 409).
- **Bugs the tests caught** (worth telling): a compensation lease race (the poller fenced the runner), a transitive
  `swagger-annotations` 2.1 from the Schema Registry client breaking `/v3/api-docs`, and the replay producer ignoring
  Testcontainers' `@ServiceConnection` (built from `KafkaProperties` instead of `KafkaConnectionDetails`).

## What Phase 4 delivers

- **Saga CHARGING step** ([ADR-0014](docs/adr/0014-payment-step-and-unknown-outcomes.md)): when every line is held,
  one transaction records `CHARGE_REQUESTED` and writes `ChargeCustomer` to the outbox. `CHARGING` has **no
  deadline**: the saga never compensates while a charge may still succeed. A booking is never `CONFIRMED` unpaid nor
  `FAILED` while holding money (aggregate + DB `CHECK`s); compensation after capture refunds first. Replies are
  applied in order with **blocking** retries, then a DLT.
- **payment-service**: commands are recorded (`PENDING`) in one short transaction and the PSP is called after
  commit, **outside any transaction**, under a lease. Dedup by idempotency key + request fingerprint (key reuse →
  DLT), one live charge per booking (partial unique index). Unknown outcomes stay `PENDING` and are resolved by a
  **status lookup by key** before any new call. Simulated PSP with outage / lost-response / latency injection;
  unresolved-work and settlement-report APIs.
- **ledger-service** ([ADR-0015](docs/adr/0015-double-entry-ledger.md)): signed double-entry postings,
  **balance enforced by a deferred constraint trigger, append-only enforced by triggers**, one entry per business
  fact (`source_key`), non-blocking retry topics. Supplier payouts under an advisory lock, value-dated on the
  supplier country's working days. Daily reconciliation (trial balance + match by PSP reference) with stored
  discrepancies and `ReconciliationCompleted`.
- **Shared outbox** moved into `libs/messaging` (`OutboxWriter`, `MANDATORY` propagation), used by booking, payment
  and ledger; Debezium connectors for all three. `BookingLine.supplierCountry` added (optional, FULL_TRANSITIVE).
- **Tests**: payment ITs on Kafka + Postgres (duplicate command, decline, lost response → one charge, PSP outage →
  pending → captured, refund + settlement report, key reuse and second charge → DLT, poison); ledger ITs (duplicates
  booked once, refund, DB refuses unbalanced/updated/deleted entries, payouts on working days, reconciliation with
  every discrepancy type, unreachable report → 502); saga ITs (declined, late reply, refund after refused confirm).
- **Bugs the tests caught** (worth telling): a double `UPDATE` with the same version in one transaction (the second
  hit its own optimistic lock and left sagas stuck in `RESERVING`); a stale Avro class still embedding the old
  `BookingLine` schema (the new field vanished until a `clean` build); DLT error headers named differently for
  blocking (`kafka_dlt-exception-*`) and non-blocking retries.

## What Phase 5 delivers

- **API gateway as the security edge** ([ADR-0016](docs/adr/0016-edge-authentication-and-identity-propagation.md)):
  - Spring Cloud Gateway (WebFlux) as an OAuth2 resource server: Keycloak JWTs are validated locally (JWKS
    signature, issuer, **audience**, expiry).
  - Route-level roles: `customer` / `ops`; unrouted paths are closed by default.
  - Client-sent identity headers are stripped and re-set from the token, and the token itself is **not forwarded**.
  - Every response carries an `X-Correlation-Id`, including 401/403/429.
- **Rate limiting** ([ADR-0017](docs/adr/0017-rate-limiting.md)):
  - Redis token buckets per customer, shared by all gateway replicas; a tighter budget for booking writes than for
    reads.
  - **Fails open** with 250 ms Redis timeouts, and Redis health is excluded from readiness.
- **Customer cancellation** ([ADR-0018](docs/adr/0018-customer-cancellation.md)):
  - `POST /bookings/{id}/cancellation` fixes the quote on supplier working-day deadlines and stores it.
  - The booking's own saga is reopened (`COMPLETED → CANCELLING → CANCELLED`): a partial refund with its own key,
    every line released with its original hold key, `BookingCancelled` with per-line cost and penalty.
  - Idempotent: a retry sends no second refund. Operator retry from `NEEDS_ATTENTION`.
  - DB `CHECK`: `CANCELLED` only when refunded (or nothing to refund).
- **Ledger reversal**:
  - a `BOOKING_CANCELLED` entry (Dr Revenue / Cr Deposits for the refund, Dr Payables / Cr Cost of sales for cost −
    penalty) that balances on its own, so it can be booked even before its confirmation;
  - supplier obligations become signed rows, so payouts pay the **net** and a cancellation after the payout is set
    off against the supplier's next payout.
- **Real e-mail**:
  - SMTP adapter (Mailpit in compose and in the IT), with the notification id as `Message-ID`;
  - bounded JavaMail timeouts; SMTP failures are retried; mail health is not part of readiness.
- **Ownership**: customers only see, book and cancel their own bookings (foreign booking = 404); `GET /bookings`
  lists the caller's bookings.
- **Keycloak + Mailpit in compose**, realm as code (`infra/keycloak/tourledger-realm.json`: roles, demo users,
  audience mapper).
- **Tests**:
  - gateway ITs with real RS256 tokens, a JWKS stub and real Redis:
    - forged, expired, wrong-audience and garbage tokens are rejected;
    - spoofed headers are overwritten, and the token is not forwarded;
    - customers get 403 on ops routes, and unrouted paths are closed;
    - 429 after the burst, with separate buckets per customer;
    - with Redis down, requests still pass (fail open).
  - Checked by hand against the real Keycloak container.
  - Saga ITs:
    - partial refund, release keys and event contents;
    - an idempotent retry;
    - `NEEDS_ATTENTION` → operator retry → `CANCELLED`;
    - ownership.
  - Ledger ITs:
    - a duplicate cancellation;
    - a cancellation after the payout (set off);
    - a cancellation booked before its confirmation.
  - Mailpit IT: event → inbox once, with Message-ID.
- **Bug the tests caught**:
  - The saga runner's local de-duplication dropped a kick that arrived while the same saga was running.
  - When the payment reply's own update fenced off that run, the saga sat idle for the whole 30 s lease.
  - The runner now runs once more after such a kick.

## What Phase 6 delivers

- **One trace per booking, across the outbox** ([ADR-0019](docs/adr/0019-observability.md)):
  - Micrometer Observation + the OpenTelemetry bridge, exported over OTLP to an OTel Collector, then Tempo.
  - The outbox row stores the W3C `traceparent`; Debezium makes it a Kafka header; the listener continues the
    trace.
  - The saga executor, the parallel supplier-call pool and Boot's `@Async` executor carry the context to their
    threads.
  - Spans: `saga run` → `saga reserving` → supplier HTTP calls, `psp charge`, `send booking_confirmed`. Ids are span
    attributes.
- **Tail sampling in the collector**: keep every error trace, every trace slower than 1 s, and a configurable share
  of the rest. Services always sample 100%.
- **Business metrics, bounded**:
  - saga step latency, outcomes by reason, and request→answer time with SLO buckets;
  - sagas per status, the longest-waiting customer, stalled runners;
  - PSP calls by operation and outcome (including `unknown`), pending money;
  - ledger facts vs duplicates, reconciliation discrepancies and age;
  - notifications; parked dead letters in every consumer; the rate limiter's Redis availability.

  How they are built:
  - Counters count **committed** facts only.
  - Gauges are read from the tables (restart-proof, the same on every replica).
  - No ids are used as tags.
- **Histograms with exemplars** for HTTP, Kafka and all `tourledger.*` timers: any percentile across instances, and
  one click from a slow bucket to its trace.
- **12 alert rules on symptoms** (`infra/observability/prometheus/alerts.yml`, validated with promtool):
  - Page: NEEDS_ATTENTION, a customer waiting more than 5 min, stalled runners, a payment with an unknown outcome,
    reconciliation discrepancies, service down, 5xx.
  - Ticket: dead letters, failed notifications, reconciliation not run, SLO burn, rate limiting off.
- **Grafana provisioned as code**:
  - data sources with trace↔metric links and Tempo's service map;
  - the "TourLedger – Overview" dashboard, top-down from "are customers and money OK?".
- **Correlation id** (from the gateway) in every log line and as the span attribute `correlation.id`.
- **`libs/observability`**, so every service gets the same conventions from one dependency, overridable per service.
- **Tests**:
  - booking IT: the client's trace id is on `BookingRequested` (request thread), `ChargeCustomer` (saga executor) and
    `BookingConfirmed` (the run kicked by the Kafka reply);
  - payment IT: a command's trace continues through the listener, the kick and the PSP call into `PaymentCaptured`;
  - gateway IT: the trace reaches the backend; Redis down → `redis_up 0`;
  - every service IT scrapes `/actuator/prometheus`;
  - ArchUnit keeps Micrometer and OpenTelemetry out of the domain.
- **Smoke-tested on the real stack**:
  - a running service's spans reached Tempo through the collector, with the right parent and `correlation.id`;
  - Prometheus scraped it and stored exemplars;
  - Grafana provisioning loaded.
- **Found on the way**:
  - New payments were raced by the recovery poller, which lost the command's trace and wasted a claim. They now have
    a kick grace.
  - The dead-letter replay template's legacy metrics clashed with Prometheus; it is observed now.
  - `processed_event` markers are now purged (30 days), as promised in ADR-0013.

## What Phase 7 delivers

- **Every service as a container** (compose profile `apps`):
  - one layered Dockerfile built from the jars Maven tested;
  - health-checked startup order;
  - one-shot registration of the outbox connectors.
- **k6 load tests, open model** (`load-tests/k6/bookings.js`, [ADR-0020](docs/adr/0020-load-and-chaos-verification.md)):
  - `accept`: ramp to 1,000 bookings/s; p99 accept latency < 150 ms.
  - `saga`: time to `CONFIRMED` with suppliers at 50–200 ms; p99 < 2 s.
  - `steady`: background traffic for chaos.
  - Bookings have three suppliers on a year-long load tour. Clients retry with the **same Idempotency-Key**, as
    real ones should.
- **Invariant checker** (`tools/invariant-checker`): the test oracle.
  - Reads all five databases and checks 15 invariants. The PSP's ledger is the bank statement.
  - Safety rules: never a second capture, a lost acknowledged booking, a failed booking holding a room, an inventory
    counter that disagrees with its holds, an unbalanced ledger, a duplicate e-mail.
  - Liveness rules must clear: every booking final, ledger caught up, customers notified. The time this takes is
    the convergence time.
  - Pure checks, unit-tested by breaking one healthy booking at a time (19 tests).
- **Seven chaos experiments** (`load-tests/chaos`): SIGKILL booking-service, payment-service, a Kafka broker or
  Debezium; freeze Postgres; flaky suppliers; a PSP that charges and loses the answer. Each runs under steady traffic,
  measures recovery and ends with the checker.
- **Results** ([report](docs/performance-and-chaos.md)):
  - A run during host memory starvation: 320 bookings, 39% of attempts timed out and were retried, 26 retries
    answered as replays. All 320 bookings exist and confirmed, each charged once: **15/15 invariants**.
  - The headline throughput and latency figures need a machine where Docker keeps ≥ 6 GB in RAM. They are pending,
    with the exact commands to produce them. No number from a starved laptop is presented as performance.
- **Found on the way**:
  - Debezium's heartbeat failed the booking connector about 10 s after start (no delegate converter for its
    `Struct`, no heartbeat topic). Integration tests were too short to see it. Fixed.
  - Kafka needs a 256 MB heap for about 250 partition replicas.
  - Load is generated inside the Docker network, because Docker Desktop's port proxy stalls under load.

## What Phase 8 delivers

- **One Helm chart, six services** (`deploy/helm`, [ADR-0021](docs/adr/0021-kubernetes-deployment-and-ci-cd.md)):
  - The umbrella chart instantiates the generic `tourledger-service` chart once per service. Only the data
    differs: port, environment, allowed callers, autoscaling.
  - Probes on Spring's liveness/readiness groups. Zero-downtime rollouts: `maxUnavailable: 0`, a `preStop` drain,
    then graceful shutdown.
  - PodDisruptionBudgets, zone/host spreading, HPA on CPU (slow scale-in, because every scale event rebalances
    Kafka partitions). Memory limits but no CPU limits.
  - Restricted pods: numeric non-root UID, read-only root filesystem, all capabilities dropped, no API token.
- **NetworkPolicies as the service map**:
  - Only the gateway reaches booking and ledger. Only booking reaches supplier. Only the gateway and ledger reach
    payment. Nothing reaches notification.
  - The gateway is reachable only from the ingress controller.
  - This enforces the trust that the identity headers of ADR-0016 rely on.
- **Same metrics, same alerts**: ServiceMonitors produce `job="tourledger"` like compose. The PrometheusRule is the
  compose rule file, and CI fails if the two copies differ.
- **Operator-managed platform** (`deploy/k8s/platform`):
  - CloudNativePG: 3 instances. One database and one role per service, and `pg_hba` rules so that a role opens only
    its own database. Logical WAL for Debezium.
  - Strimzi: KRaft with 3 dedicated controllers and 3 brokers. RF 3 / min ISR 2. Topics as `KafkaTopic` resources.
  - Debezium: Kafka Connect with the plugin built by Strimzi and the three outbox connectors as resources. The
    password comes from a Secret at runtime.
  - Schema Registry, Redis and Keycloak (operator).
  - Random-password Secrets from a script: nothing secret in Git.
- **CI/CD** (`.github/workflows/ci.yml`):
  - **Every change:** `mvnw verify` with Testcontainers ITs. Then strict manifest validation: helm lint/template,
    kubeconform against the Kubernetes and CRD schemas, actionlint, script parsing.
  - **On main:**
    - seven images built from the tested jars;
    - pushed to GHCR, tagged with the commit SHA;
    - an SBOM and provenance for each image;
    - a Trivy scan reported to code scanning.
  - Dependabot proposes the updates.
- **Load and chaos on demand** (`.github/workflows/load-test.yml`):
  - Runs the Phase 7 suite at full-size heaps on a big runner.
  - Uploads the results and puts the pass/fail lines in the run summary. These are the pending numbers of the
    report.
- **Honest limits**:
  - Validated statically, not yet installed on a live cluster.
  - Debezium slot failover is configured but not drilled.
  - Kafka TLS and ACLs, egress policies and backups are listed as next steps in [deploy/README.md](deploy/README.md).

## Roadmap

| Phase | Scope | Status |
|---|---|---|
| 1 | Architecture, domain model, event catalogue, skeleton, local infra | ✅ |
| 2 | booking-service + supplier-service, saga happy path | ✅ |
| 3 | Compensation, outbox + Debezium, idempotent consumers, retries, DLT + replay | ✅ |
| 4 | payment-service + ledger-service, CHARGING step, double-entry, reconciliation, payouts | ✅ |
| 5 | Gateway (Keycloak JWT, identity headers, Redis rate limiting), customer cancellations, real e-mail | ✅ |
| 6 | One trace per booking across the outbox, business metrics + exemplars, alerts, Grafana + Tempo | ✅ |
| 7 | Services in containers, k6 load tests, 7 chaos experiments, invariant checker, results report | ✅ (full-size numbers pending) |
| 8 | Kubernetes + Helm, operators, NetworkPolicies, GitHub Actions CI/CD, image supply chain, load workflow | ✅ |
