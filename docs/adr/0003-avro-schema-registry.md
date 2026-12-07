# ADR-0003: Avro + Schema Registry, FULL_TRANSITIVE, serialised in the service

- **Status:** Accepted
- **Date:** 2026-12-06

## Context
Six services evolve and deploy independently. Events are long-lived (replays, DLT, 7–30 day retention), so a consumer
may read a message written by a producer version from weeks ago, and vice versa. A field rename that breaks the
ledger means money that is not recorded.

## Decision
- **Avro** schemas in `libs/event-schemas` are the single source of truth; Java classes are generated at build time.
- **Confluent Schema Registry** with compatibility **`FULL_TRANSITIVE`**.
- Subject naming **`TopicRecordNameStrategy`**: one topic carries several event types (needed for per-booking ordering).
- Schema rules enforced by a unit test (`SchemaConventionsTest`): metadata envelope first, optional = `["null", T]`
  with default, enums with an `UNKNOWN` default, documented records.
- **The service serialises** (`KafkaAvroSerializer`) into the outbox `payload` column, and Kafka Connect passes the
  bytes through (`BinaryDataConverter`). Schema validation/registration happens inside the business transaction.
- Breaking changes are new message names published side by side, never in-place edits.

## Alternatives considered
| Option | Why not |
|---|---|
| **JSON without schemas** | No contract and no compatibility check, so breakage is discovered in production by the consumer. Larger messages. |
| **JSON Schema / Protobuf** in Schema Registry | Both viable. Protobuf has excellent evolution rules and tooling. Avro was chosen because it is the most common choice in the Kafka/Debezium ecosystem, has compact binary encoding without field tags, and has first-class schema resolution between writer and reader schemas. |
| **BACKWARD** (registry default) | Only guarantees new consumers read old data, which forces "consumers first" deploys. FULL_TRANSITIVE removes ordering constraints between teams at the cost of only allowing optional-with-default changes, a cost we accept. |
| **Debezium serialises to Avro** (Avro converter in Connect) | Payload columns would have to be JSON/structured, and Connect would need Confluent converter plugins. A bad payload would then only fail in Connect, after the business transaction committed. |
| **One topic per event type** + `TopicNameStrategy` | Loses ordering between event types of the same booking. |

## Consequences
- ➕ Incompatible schema changes fail CI and registration, not production consumers.
- ➕ Compact binary messages; generated, type-safe classes.
- ➕ Any deploy order works.
- ➖ Generated code and a registry dependency at runtime (serializer caches schema ids, so the registry is only hit on first use per schema).
- ➖ FULL_TRANSITIVE is strict: some "obvious" changes (renames) require a new message.
- ➖ Debugging requires a schema-aware tool (Kafka UI, included in compose).

## How to defend it
> "Events outlive deploys, so the contract has to be enforced by machines. Schemas live in one module, Java is
> generated from them, and the registry runs FULL_TRANSITIVE so producers and consumers can ship in any order.
> Conventions like 'enums need an UNKNOWN default' are unit-tested, because adding an enum symbol is the classic way
> to crash old consumers. The service serialises before writing to the outbox, so a schema problem fails the
> transaction, not the pipeline."
