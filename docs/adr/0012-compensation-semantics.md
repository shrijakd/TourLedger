# ADR-0012: Compensation semantics: release everything that may hold, retry, then park for a human

- **Status:** Accepted (implements the compensation part of [ADR-0001](0001-orchestrated-saga.md))
- **Date:** 2026-12-06

## Context
ADR-0001 says a booking either fully succeeds or is fully compensated. In practice "compensate" raises questions
that a design must answer before code is written:

1. **Which lines** must be released? Only `HELD` ones, or also lines whose hold call timed out?
2. **When** is a booking `FAILED`: when compensation starts, or when it ends?
3. What if the **release itself** fails (supplier down, 5xx, timeout) for hours?
4. What if compensation **never** succeeds? Retry forever, or give up, and then what?
5. What triggers compensation: a supplier "no", a refused confirm, or also time (a saga stuck for too long)?

## Decision
1. **Release every line that may hold inventory:** `HOLD_REQUESTED`, `HELD` and `CONFIRMED`. A `HOLD_REQUESTED`
   line had an *unknown* hold outcome (timeout, 5xx), so the supplier may hold the room. Releasing a hold that
   never existed is a harmless no-op on the supplier side, because the hold key is deterministic (`<sagaId>:<lineId>`)
   and the release is idempotent. Releasing too much costs one HTTP call; releasing too little leaks inventory.
2. **`FAILED` is published only when compensation is finished.** The saga goes `→ COMPENSATING` (the booking stays
   `PENDING`), releases in parallel, and records each `Released` outcome. Only when no line may still hold does one
   local transaction set the booking to `FAILED`, the saga to `COMPENSATED` and insert `BookingFailed` into the
   outbox. The `Booking` aggregate refuses `fail()` while a line may hold inventory (defence in depth: a saga bug
   cannot emit "failed" while suppliers still hold rooms).
3. **A release outcome is two-valued: `Released | Unknown`.** There is no "refused": a supplier answering 4xx to a
   release means *our* request is wrong, so it is treated as unknown (retry, then human) rather than "nothing held".
   `RELEASED`, `EXPIRED` and `REJECTED` hold states all mean "nothing held for us" and count as released.
   Unknown outcomes are retried with the saga's exponential backoff, only for lines not yet released.
4. **Bounded retries, then `NEEDS_ATTENTION`.** After `compensation-max-attempts` (default 20, roughly a few hours
   with backoff capped at `retry-max`) the saga is parked in `NEEDS_ATTENTION` with the last error. Supplier hold TTLs
   are the final safety net. An operator inspects `GET /api/v1/admin/sagas/needs-attention` and, after fixing the
   cause, calls `POST /api/v1/admin/sagas/{id}/retry-compensation` which resumes the same compensation (409 if the
   saga is not parked). Every step is idempotent, so a retry is always safe.
5. **Three triggers**, each with a reason code stored in `saga_instance.compensation_reason` and carried in
   `BookingFailed.reasonCode`: `SUPPLIER_REJECTED` (a definitive "no" to a hold), `SUPPLIER_CONFIRM_REFUSED`
   (a hold expired or vanished before confirmation), and `SAGA_DEADLINE_EXCEEDED` (a forward saga still running past
   its deadline, e.g. a supplier that has answered "unknown" for too long). The deadline turns "retry forever" into
   "retry until it no longer makes business sense, then undo".
6. **The runner that switches to compensation keeps its lease.** `startCompensation` sets `next_attempt_at = now +
   lease`, so the recovery poller does not claim the saga in the middle of the run (it did in an early version: the
   poller's version bump fenced the runner, and the compensation then waited a whole poll cycle).

## Alternatives considered
| Option | Why not |
|---|---|
| Release only `HELD` lines | Leaks inventory for every hold that timed out but succeeded at the supplier: the classic "timeout is not a failure" bug. |
| Mark the booking `FAILED` as soon as compensation starts | Consumers (notification, ledger) would tell the customer "failed" while suppliers still hold rooms. If compensation then gets stuck, the published state is a lie. |
| Retry compensation forever | A permanently broken request (e.g. a 4xx bug) would spin forever without anyone noticing. A bounded count plus an explicit parked state is observable and alertable. |
| Give up and mark `FAILED` after N attempts | Makes the invariant false (a "failed" booking with a held room). A human must decide; the supplier TTL is the backstop. |
| Compensate in strict reverse order, one line at a time | Lines are independent supplier holds, so order adds nothing and serial calls multiply latency. Releases run in parallel on virtual threads. |

## Consequences
- ➕ The invariant "FAILED ⇒ nothing held anywhere" holds by construction and is checked by the aggregate.
- ➕ Every stuck saga is visible (status, last error, reason) and recoverable with one idempotent API call.
- ➕ Each trigger is covered by an integration test (rejection, refused confirm, release retried through 7 × 503,
  parked after N failures then retried by an operator).
- ➖ Customers can wait longer for a `FAILED` answer while releases are retried. They see `PENDING` meanwhile.
- ➖ `NEEDS_ATTENTION` needs an alert and a runbook (Phase 6: metric `saga_needs_attention` + alert rule). *Done in Phase 6: `tourledger_sagas{status="NEEDS_ATTENTION"}` and the `SagaNeedsAttention` page, ADR-0019.*
- ➖ A booking that is `PENDING` with a `COMPENSATING` saga is an intermediate state readers must understand.

## How to defend it
> "A timeout is an unknown, so compensation releases every line that *might* hold, not just the ones we know are
> held. Releases are idempotent thanks to the deterministic hold key, so over-releasing is free. The booking only
> becomes FAILED once nothing is held, and the aggregate enforces that. Releases that keep failing are retried with
> backoff, then the saga is parked in NEEDS_ATTENTION with an operator retry endpoint, because silently giving up
> would make the invariant false, and retrying forever would hide a bug."
