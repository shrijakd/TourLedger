# Architecture Decision Records

Format: [Michael Nygard's ADR template](https://cognitect.com/blog/2011/11/15/documenting-architecture-decisions):
Context → Decision → Consequences, plus **Alternatives considered** and **How to defend it** (the interview angle).
ADRs are immutable once accepted; a changed decision gets a new ADR that supersedes the old one.

| # | Decision | Status |
|---|---|---|
| [0001](0001-orchestrated-saga.md) | Orchestrated saga for multi-supplier bookings | Accepted (refined by 0011, 0012) |
| [0002](0002-transactional-outbox-with-debezium.md) | Transactional outbox, published by Debezium CDC | Accepted |
| [0003](0003-avro-schema-registry.md) | Avro + Schema Registry, FULL_TRANSITIVE, in-app serialisation | Accepted |
| [0004](0004-database-per-service.md) | Database per service (one Postgres server locally) | Accepted (Kubernetes topology in 0021) |
| [0005](0005-hexagonal-architecture.md) | Hexagonal architecture, enforced by ArchUnit; minimal shared kernel | Accepted |
| [0006](0006-kafka-topology.md) | Kafka topology: KRaft x3, RF 3 / min ISR 2, key = bookingId | Accepted |
| [0007](0007-saga-step-transports.md) | Sync HTTP to suppliers, async Kafka to payments, 202-Accepted API | Accepted (payment step detailed in 0014) |
| [0008](0008-money-as-minor-units.md) | Money as `long` minor units; one currency per booking | Accepted |
| [0009](0009-delivery-semantics.md) | At-least-once + idempotency everywhere ("effectively once") | Accepted (retries/DLT refined by 0013) |
| [0010](0010-plain-jdbc-over-jpa.md) | Plain JDBC (JdbcClient) + explicit optimistic locking instead of JPA | Accepted |
| [0011](0011-saga-execution-and-resilience.md) | Saga execution: leases + SKIP LOCKED, version fencing, unknown outcomes, layered retries | Accepted |
| [0012](0012-compensation-semantics.md) | Compensation: release all that may hold, FAILED only when done, bounded retries then NEEDS_ATTENTION | Accepted (cancellation variant in 0018) |
| [0013](0013-consumer-retries-dlt-and-replay.md) | Consumers: shared idempotency lib, non-blocking retry topics, dead letters in a table, replay API | Accepted |
| [0014](0014-payment-step-and-unknown-outcomes.md) | Payment step: async charge, no deadline while money may move, unknown PSP outcomes resolved by lookup, blocking retries for ordered replies | Accepted |
| [0015](0015-double-entry-ledger.md) | Double-entry ledger: append-only, DB-enforced balance, business keys, daily reconciliation, payouts on supplier working days | Accepted |
| [0016](0016-edge-authentication-and-identity-propagation.md) | Keycloak JWTs validated once at the gateway; identity forwarded as headers (spoof-proof), tokens never forwarded; ownership checked in services | Accepted |
| [0017](0017-rate-limiting.md) | Redis token buckets per customer at the gateway, tighter for booking writes, failing open | Accepted |
| [0018](0018-customer-cancellation.md) | Cancellation: quote fixed at request, booking's saga reopened, partial refund, ledger reversal with signed supplier obligations | Accepted |
| [0019](0019-observability.md) | Observability: one trace per booking across the outbox (traceparent → Debezium header), bounded business metrics, tail sampling, symptom-based alerts | Accepted |
| [0020](0020-load-and-chaos-verification.md) | Load and chaos verification: open-model k6, one scripted fault per failure-matrix row, an invariant checker over all databases as the oracle | Accepted |
| [0021](0021-kubernetes-deployment-and-ci-cd.md) | Kubernetes: one generic Helm chart for six services, NetworkPolicies as the service map, operators (CloudNativePG, Strimzi) for the platform; CI ships the tested jars as images with SBOM and provenance | Accepted |
