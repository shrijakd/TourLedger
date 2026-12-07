# ADR-0001: Orchestrated saga for multi-supplier bookings

- **Status:** Accepted (key format and execution details refined by [ADR-0011](0011-saga-execution-and-resilience.md),
  compensation by [ADR-0012](0012-compensation-semantics.md))
- **Date:** 2026-12-06

## Context
A booking reserves 3–60 supplier services (hotels, coaches, guides...) owned by independent systems, then charges
the customer. Business rule: **fully succeed or fully compensate**, with no partial bookings. There is no shared
database or transaction manager across suppliers, payment and booking, and suppliers are external HTTP systems that
cannot join a distributed transaction anyway.

## Decision
Use an **orchestrated saga**, owned by booking-service:

- A persisted `saga_instance` (state, current step, per-line step status, attempt counters, `next_attempt_at`,
  deadline) drives the flow: **reserve all → charge → confirm all**, or **compensate** in reverse.
- Each step is idempotent with a **deterministic key** (`<sagaId>:<lineId>`: one hold resource per line, and
  confirm/release are transitions of it), so re-execution after a crash is safe.
- Each step is "record intent → call → record outcome", each record a separate short local transaction.
- A recovery worker resumes stalled sagas using `SELECT ... FOR UPDATE SKIP LOCKED`.
- The `Booking` aggregate independently enforces the invariant (cannot `fail()` while any line may hold inventory),
  so a saga bug cannot produce a partial booking. That is defence in depth.
- Compensations are retried until they succeed. If retries are exhausted the saga moves to `NEEDS_ATTENTION`
  and alerts, and supplier hold TTLs act as the final safety net.

## Alternatives considered
| Option | Why not |
|---|---|
| **2PC / XA** | Suppliers are third-party HTTP APIs and cannot participate. Even internally, XA locks resources across the network, and a coordinator failure blocks everyone. |
| **Choreography** (each service reacts to the previous service's events) | Works for 2–3 steps. With N parallel supplier holds, a charge step and conditional compensation, the flow becomes implicit and spread across services: nobody can answer "what state is booking X in?", cyclic event dependencies appear, and adding a step means changing several services. |
| **Workflow engine** (Temporal, Camunda) | An excellent production choice. Rejected *for this project* because the goal is to demonstrate the mechanics (state persistence, idempotency, recovery) rather than delegate them, and to avoid one more heavy runtime. The saga is modelled so that migrating to Temporal later would be mechanical. |

## Consequences
- ➕ One place shows the full state of every booking, which makes debugging and support simple.
- ➕ Compensation logic is explicit, ordered and testable.
- ➕ Parallel supplier holds (virtual threads) keep latency low despite many suppliers.
- ➖ booking-service is a central coordinator and must be highly available (mitigated: stateless instances + DB-backed saga state).
- ➖ Sagas give **ACD without I**: other readers can see intermediate states (`PENDING` with some lines `HELD`).
  This is acceptable, because a booking in `PENDING` is clearly "in progress" to every client.
- ➖ More code than choreography for trivial flows.

## How to defend it
> "Bookings span external suppliers that can't join a transaction, so 2PC is out. I picked orchestration over
> choreography because the flow has parallel fan-out and conditional compensation, and I want one component that can
> answer 'where is booking X?'. Every step has a deterministic idempotency key, so a crash mid-step is fixed by simply
> re-running the step. The aggregate refuses to fail while a supplier may still hold inventory, so even a buggy
> saga can't produce a partial booking. The key subtlety is that a timeout is *unknown*, not *failed*, and it must be
> compensated too."
