# ADR-0005: Hexagonal architecture, enforced by ArchUnit; minimal shared kernel

- **Status:** Accepted
- **Date:** 2026-12-06

## Context
The valuable logic here is business rules (no partial bookings, working-day deadlines, balanced ledger). It must be
testable in milliseconds without Kafka or Postgres, and survive infrastructure changes (e.g. swapping the HTTP
client or the persistence technology).

## Decision
Every service uses **ports & adapters**:

```
com.tourledger.<service>
├── domain/            pure Java: aggregates, value objects, domain rules. No Spring, JPA, Kafka, Avro.
├── application/
│   ├── port/in/       use-case interfaces (driving ports)
│   ├── port/out/      what the application needs (repositories, gateways, outbox)
│   ├── service/       use-case implementations; own the transaction boundary
│   └── saga/          (booking only) orchestrator
├── adapter/
│   ├── in/            web (REST), messaging (Kafka listeners), scheduler
│   └── out/           persistence (plain JDBC, ADR-0010), supplier/psp clients, outbox
└── config/            Spring wiring
```

- Dependencies point **inwards only**: adapter → application → domain. **ArchUnit tests fail the build** if the
  domain imports Spring/JPA/Kafka/Avro, if application imports adapters, or if inbound adapters call outbound adapters.
- Domain objects are **separate from persistence rows**; mapping lives in the persistence adapter (plain JDBC, see ADR-0010).
- Avro-generated event classes are used **only in adapters**; the domain never sees a wire format.
- **Shared kernel** (`libs/shared-kernel`) contains only `Money` and `WorkingDayCalendar`: tiny, stable, zero
  dependencies, needed by several contexts with identical semantics. Nothing else is shared.

## Alternatives considered
| Option | Why not |
|---|---|
| **Classic layered** (controller → service → repository with JPA entities as the model) | Fast to start, but JPA annotations and lazy-loading concerns leak into business rules, and rules become hard to unit test. |
| **Annotate domain classes with JPA** (pragmatic hexagonal) | Saves the mapping code, but couples aggregate design to ORM constraints (no-arg constructors, mutable fields, proxies). Rejected for the core aggregates; acceptable for simple read models. |
| **Large shared "common" library** | Becomes a coupling magnet: every change forces coordinated releases of all services. |

## Consequences
- ➕ `BookingTest` exercises every business rule in milliseconds without starting Spring.
- ➕ Infrastructure is replaceable per adapter; architecture rules are checked, not just hoped for.
- ➖ Mapping code between domain, JPA entities, DTOs and Avro classes.
- ➖ More packages; requires discipline (which ArchUnit supplies).

## How to defend it
> "The business rules are the asset, so they live in a framework-free domain I can test in milliseconds. Adapters
> depend on the domain, never the reverse, and that is enforced by ArchUnit in the build, not by code review.
> I accept the mapping boilerplate in exchange. The shared kernel is deliberately just Money and the working-day
> calendar, because shared libraries tend to grow into a distributed monolith."
