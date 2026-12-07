# TourLedger — Zero-Loss Group Tour Booking & Double-Entry Payments Core

[![CI](https://github.com/shrijakd/TourLedger/actions/workflows/ci.yml/badge.svg)](https://github.com/shrijakd/TourLedger/actions/workflows/ci.yml)
![Java 21](https://img.shields.io/badge/Java-21%20(Virtual%20Threads)-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5-6DB33F?logo=springboot&logoColor=white)
![Apache Kafka](https://img.shields.io/badge/Kafka-4.3%20(KRaft)-231F20?logo=apachekafka&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-17-4169E1?logo=postgresql&logoColor=white)
![Kubernetes](https://img.shields.io/badge/Kubernetes-Helm%20%2B%20Operators-326CE5?logo=kubernetes&logoColor=white)

**TourLedger** is a distributed, event-driven group-tour booking and payments platform engineered for **zero-loss financial integrity**. A single tour booking coordinates multiple independent suppliers (hotels, coaches, guides) alongside payment capture, customer notifications, and an **append-only double-entry accounting ledger**—guaranteeing that every booking either **fully succeeds or is fully compensated**, with every cent balanced and auditable.

Designed and verified with **Hexagonal Architecture**, **Orchestrated Sagas**, **Transactional Outbox + Debezium CDC**, **Avro Schema Evolution**, **OpenTelemetry Distributed Tracing**, **Chaos Engineering**, and **Kubernetes/Helm GitOps**.

---

## Core Engineering Guarantees

| ID | Guarantee | Architectural Mechanism |
|---|---|---|
| **G1** | **No Partial Bookings** | Orchestrated saga with persisted step-by-step state (`intent → call → outcome`), lease fencing, `SKIP LOCKED` recovery, and parallel compensations. Aggregates refuse to mark `FAILED` while any supplier hold may remain active. |
| **G2** | **No Lost Events** | Transactional Outbox (`Propagation.MANDATORY`) within the business database transaction → PostgreSQL Logical WAL → Debezium CDC → Kafka (`RF=3`, `min.insync.replicas=2`, `acks=all`). |
| **G3** | **No Double Charges or Duplicate Effects** | Caller-supplied `Idempotency-Key` with request-body fingerprinting on every REST/Kafka hop, `processed_event` deduplication inside consumer transactions, and PSP status lookup by key before any retry. |
| **G4** | **Money Always Balances** | Append-only double-entry journal enforced by PostgreSQL deferred constraint triggers (`SUM(signed_amount) = 0`), supplier-country working-day payout scheduling, and automated daily PSP reconciliation. |

---

## Architecture & Workflows

### 1. System Topology

```mermaid
flowchart LR
    Client(["Client / Agency"]) -->|"HTTPS + JWT"| GW["API Gateway\n(Keycloak JWT + Redis Rate Limit)"]

    GW -->|"/api/v1/bookings"| BS["booking-service\n(Saga Orchestrator)"]
    GW -->|"/api/v1/payments"| PS["payment-service\n(PSP + Fault Sim)"]
    GW -->|"/api/v1/ledger"| LS["ledger-service\n(Double-Entry Journal)"]

    BS -->|"HTTP + Resilience4j\n(Retry / CB / Bulkhead)"| SS["supplier-service\n(Inventory & Holds)"]

    BS -->|"Outbox TX"| DB1[("booking_db\nPostgres 17")]
    PS -->|"Outbox TX"| DB2[("payment_db\nPostgres 17")]
    LS -->|"Outbox TX"| DB3[("ledger_db\nPostgres 17")]
    SS --> DB4[("supplier_db\nPostgres 17")]

    DB1 & DB2 & DB3 -->|"WAL CDC"| DBZ["Debezium Connect\n(EventRouter)"]
    DBZ -->|"Avro + traceparent"| KAFKA{{"Apache Kafka x3\n(KRaft + Schema Registry)"}}

    KAFKA -->|"Commands & Replies"| PS
    KAFKA -->|"Payment Replies"| BS
    KAFKA -->|"Domain Events"| LS
    KAFKA -->|"Booking Events"| NS["notification-service\n(SMTP / Mailpit)"]
    NS --> DB5[("notification_db\nPostgres 17")]
```

### 2. Booking Saga & Compensation Workflow

Every booking executes as a durable state machine. Network timeouts or `5xx` responses are treated as **unknown outcomes** (retried with the exact same idempotency key), never blindly assumed to have failed or succeeded.

```mermaid
sequenceDiagram
    autonumber
    actor Client
    participant GW as API Gateway
    participant BS as booking-service (Saga)
    participant SS as supplier-service
    participant K as Kafka (Outbox CDC)
    participant PS as payment-service
    participant LS as ledger-service
    participant NS as notification-service

    Client->>GW: POST /api/v1/bookings (JWT + Idempotency-Key)
    GW->>BS: Forward with X-Customer-Id & X-Correlation-Id
    BS-->>Client: 202 Accepted + Location

    par Parallel Supplier Holds (Virtual Threads)
        BS->>SS: PUT /holds/{key} (Hotel, Coach, Guide)
        SS-->>BS: 200 HELD (TTL + optimistic lock)
    end

    alt All Lines Held
        BS->>K: Outbox: ChargeCustomer (traceparent)
        K->>PS: Consume ChargeCustomer
        PS->>PS: Record PENDING -> Call PSP outside TX
        PS->>K: Outbox: PaymentCaptured
        K->>BS: Consume PaymentCaptured
        BS->>SS: Confirm all holds
        BS->>K: Outbox: BookingConfirmed
        par Downstream Consumers
            K->>LS: Book Revenue, Deposits & Supplier Payables
            K->>NS: Send Confirmation E-mail
        end
    else Supplier Rejects or Payment Declined
        opt Payment was Captured
            BS->>K: Outbox: RefundPayment
            K->>PS: Execute Refund -> PaymentRefunded
        end
        par Parallel Release Compensation
            BS->>SS: DELETE /holds/{key} (every held/requested line)
        end
        BS->>K: Outbox: BookingFailed
        K->>NS: Send Failure Notification
    end
```

### 3. Transactional Outbox, CDC & Consumer Resilience

```mermaid
flowchart LR
    TX["Business Transaction\n(Domain Update + Outbox Insert\n+ W3C traceparent)"] -->|"Commit"| WAL["PostgreSQL\nLogical WAL"]
    WAL -->|"Debezium\nEventRouter"| TOPIC["Kafka Source Topic\n(Avro + Schema Registry)"]
    TOPIC -->|"Idempotent Consumer\n(processed_event TX)"| HANDLER["Side Effect\n(Ledger / Payment / Email)"]

    HANDLER -->|"Transient Error"| RETRY["Non-Blocking Retry Topics\n(1s -> 10s -> 60s)"]
    RETRY -->|"Exhausted / Poison"| DLT["Dead Letter Topic\n& dead_letter Table"]
    DLT -->|"Admin Replay API\n(tourledger-replay-of)"| TOPIC
```

### 4. Customer Cancellation & Double-Entry Reversal

1. `POST /api/v1/bookings/{id}/cancellation` evaluates per-line cancellation deadlines using **supplier-country working-day calendars** (`WorkingDayCalendar`) and persists a fixed quote.
2. The saga transitions `COMPLETED → CANCELLING → CANCELLED`: issues a partial refund via `payment-service` (with its own idempotency key), releases all supplier holds, and emits `BookingCancelled`.
3. `ledger-service` posts a self-balancing `BOOKING_CANCELLED` reversal (`Dr Revenue / Cr Deposits` for the refund; `Dr Payables / Cr Cost of Sales` for `cost − penalty`). If a supplier payout has already settled, the negative obligation is automatically netted against the supplier's next payout.

---

## Services & Modules

| Module | Responsibility | Key Patterns |
|---|---|---|
| [`services/api-gateway`](services/api-gateway) | Public edge (port `8080`): Keycloak OAuth2/JWT validation (JWKS, issuer, audience), role-based routing, header sanitization, Redis distributed token-bucket rate limiting (fails open at 250 ms). | Spring Cloud Gateway WebFlux, Redis RateLimiter |
| [`services/booking-service`](services/booking-service) | Tour catalog, booking aggregate, orchestrated saga runner with leases, `SKIP LOCKED` recovery, working-day cancellation quotes, and outbox publishing. | Hexagonal Architecture, Virtual Threads, Resilience4j |
| [`services/supplier-service`](services/supplier-service) | Inventory management per product/day, idempotent holds with TTL sweeper, release tombstones, optimistic locking + DB `CHECK` constraints, and runtime fault-injection simulator. | Optimistic Concurrency, Idempotency Fingerprinting |
| [`services/payment-service`](services/payment-service) | Async Kafka command handler for charges/refunds, `PENDING` state tracking, PSP calls outside DB transactions, status-lookup deduplication on unknown outcomes, and settlement reporting. | Outbox CDC, Lease Fencing, Fault Injection |
| [`services/ledger-service`](services/ledger-service) | Append-only double-entry journal, DB-enforced zero-sum balance triggers, working-day supplier payouts under advisory locks, and daily PSP reconciliation. | Double-Entry Accounting, Deferred Triggers |
| [`services/notification-service`](services/notification-service) | Event-driven customer e-mail dispatcher (SMTP / Mailpit) with non-blocking retry topics, poison-message DLT isolation, and operator replay API. | Non-Blocking Retries, DLT Replay |
| [`libs/shared-kernel`](libs/shared-kernel) | Zero-dependency domain primitives: exact minor-unit `Money` and `WorkingDayCalendar`. | Domain-Driven Design |
| [`libs/event-schemas`](libs/event-schemas) | 11 Avro event contracts (`BookingRequested`, `ChargeCustomer`, `PaymentCaptured`, etc.) + `SchemaConventionsTest` enforcing `FULL_TRANSITIVE` compatibility. | Contract-First Events |
| [`libs/messaging`](libs/messaging) | Shared `OutboxWriter` (`Propagation.MANDATORY` + trace propagation), idempotent consumer base, `dead_letter` store, and replay controller. | Transactional Outbox, Idempotency |
| [`libs/observability`](libs/observability) | Unified OpenTelemetry tracing, `X-Correlation-Id` MDC propagation, Micrometer business timers/gauges, and Prometheus exemplar wiring. | Distributed Tracing, Metrics |
| [`tools/invariant-checker`](tools/invariant-checker) | Standalone cross-database audit CLI that inspects all 5 Postgres databases after load/chaos runs against **15 safety and liveness invariants**. | Formal Oracle Verification |

---

## Tech Stack

| Layer | Technologies |
|---|---|
| **Language & Framework** | Java 21 (Virtual Threads), Spring Boot 3.5, Spring Cloud Gateway 2025.0, Plain JDBC (`JdbcClient`) |
| **Event Streaming & CDC** | Apache Kafka 4.3 (3-broker KRaft, RF 3 / min ISR 2), Debezium 3.7, Confluent Schema Registry (Avro) |
| **Data & Caching** | PostgreSQL 17 (database-per-service + logical WAL), Flyway, Redis 8 |
| **Security & Resilience** | Keycloak (OAuth2 / OIDC RS256 JWTs), Resilience4j (Retry, Circuit Breaker, Bulkhead), RFC 9457 Problem Details |
| **Observability** | OpenTelemetry Collector (tail sampling), Grafana Tempo, Prometheus (exemplars + 12 alert rules), Grafana |
| **Testing & Chaos** | JUnit 5, ArchUnit (hexagonal & domain purity checks), Testcontainers, WireMock, k6, Chaos Scripts |
| **Deployment & CI/CD** | Docker Compose, Kubernetes (CloudNativePG, Strimzi, Debezium), Helm Charts, GitHub Actions, Trivy, SBOM |

---

## Observability, Load Testing & Chaos Verification

### End-to-End Distributed Tracing & Metrics
- **Single Trace Across Boundaries**: W3C `traceparent` is captured at the API Gateway, persisted into the PostgreSQL `outbox` row, forwarded as a Kafka header by Debezium, and resumed by downstream consumers across virtual threads and `@Async` pools.
- **Prometheus & Exemplars**: Bounded business metrics (`tourledger_saga_duration`, `tourledger_psp_calls`, `tourledger_ledger_entries`, `tourledger_dead_letters`) attach trace exemplars so any latency spike links directly to its exact trace in Grafana Tempo.
- **Symptom-Based Alerting**: 12 Promtool-validated rules in [`infra/observability/prometheus/alerts.yml`](infra/observability/prometheus/alerts.yml) alert on `NEEDS_ATTENTION` sagas, customer wait > 5 min, unknown-outcome payments, reconciliation discrepancies, and parked dead letters.

### Load Testing, Chaos Engineering & Invariant Oracle
- **k6 Open-Model Scenarios** ([`load-tests/k6/bookings.js`](load-tests/k6/bookings.js)):
  - `accept`: ramps to **1,000 bookings/s** targeting `p99 < 150 ms`.
  - `saga`: end-to-end `POST → CONFIRMED` targeting `p99 < 2 s` under 50–200 ms simulated supplier latency, including client retries with identical `Idempotency-Key`s.
- **7 Scripted Chaos Experiments** ([`load-tests/chaos/`](load-tests/chaos)): `SIGKILL` `booking-service`, `payment-service`, a Kafka broker, or Debezium; freeze PostgreSQL; inject flaky suppliers; and trigger PSP lost-response storms under steady traffic.
- **15 Cross-Database Invariants** ([`tools/invariant-checker`](tools/invariant-checker)): Audits all 5 databases after every load/chaos run—verifying zero duplicate captures, zero lost acknowledged bookings, zero orphaned supplier holds, zero unbalanced ledger entries, and zero duplicate e-mails.

---

## Quick Start

### Prerequisites
- Docker Desktop (~6 GB RAM allocated)
- JDK 21 (optional — you can also run Maven inside Docker)

### 1. Start Infrastructure & Run Verification Suite

```bash
# Start Kafka (x3 KRaft), Schema Registry, Debezium Connect, Postgres, Redis, Keycloak, Mailpit & Kafka UI
docker compose up -d

# Verify all containers are healthy
docker compose ps

# Build and run unit, ArchUnit, and Testcontainers integration tests
./mvnw verify          # Windows: mvnw.cmd verify
```

### 2. Run Services Locally

```bash
# Start services in separate terminals
./mvnw -pl services/supplier-service     -am spring-boot:run   # :8102
./mvnw -pl services/payment-service      -am spring-boot:run   # :8103
./mvnw -pl services/booking-service      -am spring-boot:run   # :8101
./mvnw -pl services/ledger-service       -am spring-boot:run   # :8104
./mvnw -pl services/notification-service -am spring-boot:run   # :8105
./mvnw -pl services/api-gateway          -am spring-boot:run   # :8080

# Register Debezium outbox connectors (booking, payment, ledger)
./infra/debezium/register-connectors.sh
```

### 3. Local Endpoints

| Component | URL |
|---|---|
| **API Gateway** (Public Entry Point) | `http://localhost:8080` |
| **Swagger UI** (Booking / Supplier) | `http://localhost:8101/swagger-ui.html` · `http://localhost:8102/swagger-ui.html` |
| **Kafka UI** (Topics, Avro Schemas, Connectors) | `http://localhost:8090` |
| **Keycloak** (`admin/admin`, realm `tourledger`) | `http://localhost:8180` |
| **Mailpit** (Captured Customer E-mails) | `http://localhost:8025` |
| **Grafana** (`--profile observability`) | `http://localhost:3000` |
| **Prometheus** (`--profile observability`) | `http://localhost:9090` |

### 4. End-to-End API Walkthrough

```bash
# 1. Obtain a customer JWT from Keycloak (demo users: agency-42, agency-7, ops-alice)
TOKEN=$(curl -s http://localhost:8180/realms/tourledger/protocol/openid-connect/token \
  -d grant_type=password -d client_id=tourledger-demo -d username=agency-42 -d password=agency-42 | jq -r .access_token)

# 2. Submit a multi-supplier group tour booking (202 Accepted)
curl -i -X POST http://localhost:8080/api/v1/bookings \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: demo-order-0001" \
  -d '{
    "tourId": "7f3c0000-0000-4000-8000-000000000001",
    "customerId": "agency-42",
    "paymentMethodToken": "tok_visa",
    "lines": [
      {"segmentId": "7f3c0000-0000-4000-8000-0000000000a1", "supplierType": "HOTEL", "supplierId": "HTL-PAR-001",
       "productCode": "DBL-STD", "serviceDate": "2027-05-03", "quantity": 20,
       "unitCost": {"amount": "100.00", "currency": "EUR"}, "unitSellPrice": {"amount": "130.00", "currency": "EUR"},
       "cancellationPolicy": {"freeCancellationWorkingDays": 3, "penaltyPercentAfterDeadline": 50}},
      {"segmentId": "7f3c0000-0000-4000-8000-0000000000a1", "supplierType": "COACH", "supplierId": "BUS-FR-42",
       "productCode": "COACH-49", "serviceDate": "2027-05-04", "quantity": 1,
       "unitCost": {"amount": "800.00", "currency": "EUR"}, "unitSellPrice": {"amount": "1000.00", "currency": "EUR"},
       "cancellationPolicy": {"freeCancellationWorkingDays": 1, "penaltyPercentAfterDeadline": 100}}
    ]
  }'

# 3. Inspect booking state, cancellation quote, and ledger entries
curl -H "Authorization: Bearer $TOKEN" http://localhost:8080/api/v1/bookings/{id}
curl -H "Authorization: Bearer $TOKEN" "http://localhost:8080/api/v1/bookings/{id}/cancellation-quote?date=2027-04-30"
```

### 5. Run Full-Stack Load & Chaos Tests

```bash
./mvnw -DskipTests package
docker compose --env-file load-tests/lean.env --profile apps --profile tools build
docker compose --env-file load-tests/lean.env --profile apps up -d booking-service supplier-service payment-service ledger-service notification-service debezium-init

./load-tests/run-load.sh accept 1000 60s
./load-tests/run-load.sh saga 50 3m
./load-tests/chaos/run-all.sh 30 3m
docker compose --profile tools run --rm invariant-checker
```

---

## Kubernetes Deployment & CI/CD

TourLedger ships with production-ready Kubernetes manifests and an umbrella Helm chart ([`deploy/helm/tourledger`](deploy/helm/tourledger)):

- **Zero-Trust Service Mesh Boundaries**: `NetworkPolicy` resources enforce that only `api-gateway` reaches `booking-service` and `ledger-service`, only `booking-service` reaches `supplier-service`, and `notification-service` accepts no ingress.
- **Operator-Managed Platform** ([`deploy/k8s/platform`](deploy/k8s/platform)): CloudNativePG (3-instance cluster with per-service roles & logical WAL), Strimzi KRaft Kafka + Debezium Connect, Schema Registry, Redis, and Keycloak.
- **GitHub Actions Supply Chain** ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)): Runs `mvnw verify` with Testcontainers, `helm lint`, `kubeconform` schema validation, `actionlint`, builds layered container images to GHCR with **SBOM + provenance attestations**, and runs **Trivy** vulnerability scans.

```bash
./deploy/k8s/platform/create-secrets.sh
kubectl apply -k deploy/k8s/platform
helm dependency build deploy/helm/tourledger
helm upgrade --install tourledger deploy/helm/tourledger -n tourledger \
  --set global.imageRegistry=ghcr.io/shrijakd --set global.imageTag=<sha>
```

---

## Documentation

| Document | Contents |
|---|---|
| [Architecture Guide](docs/architecture.md) | System context, service boundaries, saga sequence diagrams, failure matrix, and scaling |
| [Domain Model](docs/domain-model.md) | Aggregates, state machines, invariants, working-day cancellation rules, and chart of accounts |
| [Event Catalogue](docs/event-catalogue.md) | Kafka topics, Avro envelopes, outbox schema, and compatibility rules |
| [Architecture Decision Records](docs/adr/README.md) | 21 ADRs covering sagas, Debezium CDC, plain JDBC, double-entry ledger, JWT edge, and observability |
| [Performance & Chaos Report](docs/performance-and-chaos.md) | Load targets, methodology, invariant checks, and chaos experiment analysis |
| [Kubernetes Deployment Guide](deploy/README.md) | Operator prerequisites, secret management, installation order, and upgrades |
