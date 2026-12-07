# ADR-0011: Saga execution model: leases, fencing, unknown outcomes, layered retries

- **Status:** Accepted
- **Date:** 2026-12-06
- **Refines:** [ADR-0001](0001-orchestrated-saga.md)

## Context
ADR-0001 chose an orchestrated saga. Phase 2 had to decide how it actually runs on N booking-service instances,
how it calls unreliable suppliers, and what it does when a call's outcome is unknown.

## Decision

**1. Idempotency key = the hold resource.** Each line has exactly one supplier resource, keyed `<sagaId>:<lineId>`.
`PUT /holds/{key}` creates it (or returns it), and `confirm` / `release` are state transitions of the same resource.
The supplier stores a fingerprint of the request body: the same key with a different body is a client bug (422),
not a replay. A release of an unknown key writes a RELEASED **tombstone**, so a hold request that arrives *after* its
compensation reserves nothing.

**2. Outcomes are three-valued.** `Held | Rejected | Unknown` (and `Confirmed | Refused | Unknown`). Only a definitive
supplier answer is a "no". Timeouts, 5xx, 429, an open circuit and a full bulkhead are `Unknown`: the line stays
`HOLD_REQUESTED` and the step is retried *with the same key*. Never treat a timeout as a failure: the hold may exist.

**3. Step shape: intent → call → outcome.** TX1 marks lines `HOLD_REQUESTED`; the HTTP calls run outside any
transaction (parallel, virtual threads); TX2 re-loads the aggregate and applies every outcome at once.

**4. Leases instead of locks.** `saga_instance.next_attempt_at` is a lease. A run happens either
(a) right after the booking commits (`@TransactionalEventListener(AFTER_COMMIT)`), or (b) when the recovery poller
claims due sagas with `UPDATE ... WHERE saga_id IN (SELECT ... FOR UPDATE SKIP LOCKED) RETURNING saga_id`,
pushing `next_attempt_at` forward by the lease. (a) is only a latency optimisation; (b) alone completes every saga.

**5. Fencing.** Claiming bumps `version`. A run writes with the version it *started* with, so a runner whose lease
expired (GC pause, slow network) and was taken over fails its optimistic update and steps back instead of
overwriting the new owner's progress.

**6. Two retry layers, different jobs.**
| Layer | Handles | Budget |
|---|---|---|
| Resilience4j Retry (in-call) | blips: one 503, one dropped connection | 3 attempts, 200 ms × 2ⁿ |
| Saga retry (`scheduleRetry`) | outages: supplier down for minutes | exponential backoff with equal jitter, 500 ms → 30 s cap, until the saga deadline (10 min), then compensate |

Order of decorators: **Retry → CircuitBreaker → Bulkhead → HTTP**, one set per supplier type. The bulkhead stops a
slow hotel API from starving coach and guide calls. The open breaker turns calls into fast `Unknown`s, so a dead
supplier costs nothing while the saga waits. Timeout budget: read timeout 2 s × 3 attempts ≪ lease 30 s.

## Alternatives considered
| Option | Why not |
|---|---|
| Separate keys per action (`…:hold`, `…:confirm`) | Two resources for one thing. Confirm must refer to the hold anyway, and a release could race a hold under a different key. One resource with state transitions is simpler and makes the tombstone possible. |
| Pessimistic `SELECT FOR UPDATE` held during the supplier call | Holds a DB connection and row lock for seconds; a slow supplier exhausts the pool. |
| Treat timeout as failure and compensate immediately | Still must release (the hold may exist), so it saves nothing, and it turns transient blips into lost sales. |
| Only in-call retries | A 2-minute supplier outage would block request threads or fail bookings that would have succeeded. |
| Temporal / workflow engine | See ADR-0001: a fine production choice; here the mechanics are the point. |

## Consequences
- ➕ Any instance can crash at any line of code: the lease expires, another instance re-runs the step with the same
  keys, and the supplier returns the original results.
- ➕ No distributed lock service is needed; Postgres provides claiming (SKIP LOCKED) and fencing (version).
- ➖ Up to one lease period (30 s) of extra latency for a saga whose runner crashed.
- ➖ At-least-once calls to suppliers: correctness relies on supplier idempotency (true for our supplier-service; for
  real third parties without it, an adapter must "look up before retry").

## How to defend it
> "Every supplier call has three outcomes, not two: yes, no, and I don't know. 'I don't know' is retried with the
> same idempotency key, never assumed to be a no. Sagas are leased rows claimed with SKIP LOCKED, and the claim bumps
> a version that works as a fencing token, so a zombie runner can't overwrite progress. Short in-call retries handle
> blips and the saga's own backoff handles outages, and the timeout budget guarantees a call never outlives its lease."
