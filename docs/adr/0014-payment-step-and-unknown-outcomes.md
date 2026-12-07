# ADR-0014: The payment step: async charge, no deadline while money may move, unknown outcomes resolved by lookup

- **Status:** Accepted (implements the payment transport of [ADR-0007](0007-saga-step-transports.md); adds an
  exception to point 2 of [ADR-0013](0013-consumer-retries-dlt-and-replay.md))
- **Date:** 2026-12-06

## Context
Phase 4 adds the step where real money moves. Charging is not like holding a hotel room:

- A hold that is released by mistake costs a re-booking. A charge that is **declined by mistake after it went
  through**, or **made twice**, takes a customer's money for nothing. Both are reportable incidents.
- Payment providers (PSPs) time out. A timeout says nothing about the charge: it may have happened.
- The saga talks to payment-service over Kafka (ADR-0007), so replies can be late, duplicated or (during an outage)
  hours away.

Questions: how does the saga wait for a reply, when (if ever) does it give up, how does payment-service avoid double
charges, and in what order must replies be applied?

## Decision

### Booking saga (booking-service)
1. **New saga state `CHARGING`.** When every line is held, ONE transaction moves the booking's payment state to
   `CHARGE_REQUESTED`, writes a `ChargeCustomer` command to the outbox (idempotency key `<sagaId>:charge`) and parks
   the saga in `CHARGING`.
2. **`CHARGING` has no deadline.** The saga deadline (which triggers compensation) applies to `STARTED`,
   `RESERVING` and `CONFIRMING` only. A late poll in `CHARGING` records "no payment reply yet" and waits; it never
   re-sends the command and never compensates. Reason: compensating while the charge may still succeed would
   release the holds of a booking the customer has paid for.
3. **Money invariant, enforced by the aggregate and by DB `CHECK` constraints:** a booking is `CONFIRMED` only with
   payment `CAPTURED`; it is `FAILED` only when no money is held (`NOT_REQUESTED`, `DECLINED` or `REFUNDED`).
   Compensation of a captured booking first sends `RefundPayment` (`<sagaId>:refund`), releases the holds, and
   waits for `PaymentRefunded` before failing the booking. That wait does not count towards `NEEDS_ATTENTION`.
4. **Replies are applied with blocking retries** (`DefaultErrorHandler`, 0.5 s doubling to 5 s, ~30 s, then
   `tourledger.payment.events.booking-service.dlt`). Replies of one booking are on one partition and must stay in
   order: a `PaymentRefunded` must never overtake its `PaymentCaptured`. Non-blocking retry topics would reorder
   them. Poison messages and replies the booking refuses skip the retries.

### payment-service
5. **Record first, call later.** The command listener only inserts a `PENDING` payment (one short transaction).
   After commit, a virtual thread calls the PSP. The PSP is **never called inside a database transaction**: a slow
   PSP would hold a connection, and a rollback cannot undo a charge anyway (the simulator fails fast if it is).
6. **Two dedup layers.** The command's idempotency key is unique in `payment`; a redelivered command (new eventId,
   same key) is a no-op. A request fingerprint (SHA-256 of booking, customer, amount, token) is stored with the key:
   same key + different content = `IdempotencyKeyReuseException`, straight to the DLT. A partial unique index allows
   one live (non-declined) charge per booking, whatever the key.
7. **Intent → call → outcome with a lease.** `TX1` leases the row (`attempts + 1`, `next_attempt_at = now + 30 s`);
   the PSP call runs outside any transaction; `TX2` writes the outcome and the reply event (outbox) guarded by
   `version`. The after-commit kick and the recovery poller of every instance use the same lease, so they never
   call the PSP for the same payment at the same time.
8. **Unknown outcome = stay `PENDING`, then ask.** Any PSP failure keeps the payment `PENDING` with `last_error`
   and an exponential backoff (1 s → 1 min, forever). Every later attempt starts with a **status lookup by
   idempotency key**; only if the PSP has never seen the key is it charged (with the same key, so even that is
   safe). Nothing is ever declined because "we don't know". `GET /api/v1/payments/unresolved` lists what is still
   pending, for alerting.
9. **No re-publish on duplicates.** The reply is written to the outbox in the same transaction as the outcome, so it
   is guaranteed to reach Kafka; a duplicate command does not need to trigger it again.
10. **Simulated PSP with fault injection** (`PUT /api/v1/admin/psp-simulation`): outage before processing, response
    lost after processing (the double-charge trap), latency. It keeps its own book (`psp_simulator_transaction`)
    and honours idempotency keys like a real PSP.

## Alternatives considered
| Option | Why not |
|---|---|
| Saga deadline on `CHARGING` too, compensate on timeout | Releases holds and fails a booking whose charge may still succeed: customer pays, gets nothing. A late reply is a monitoring problem, not a reason to guess. |
| Re-send `ChargeCustomer` on timeout | Safe thanks to the key, but useless: the command is already durable in Kafka; re-sending only adds noise. |
| Synchronous HTTP charge from the saga | Couples saga latency to PSP latency and breaks under PSP outages (ADR-0007). |
| Call the PSP inside the listener's transaction | Holds a DB connection for PSP latency and blocks the partition; a crash after charging but before commit loses the result. |
| Mark timeouts `FAILED` and let the customer retry | The classic double charge: the first attempt went through, the retry charges again. |
| Status `UNKNOWN` separate from `PENDING` | Both are handled the same way (ask the PSP first), so one state is simpler; `last_error` tells them apart for operators. |
| Non-blocking retries for saga replies | Reorders replies of one booking (refund before capture). Kept for notification/ledger, where order does not matter. |

## Consequences
- ➕ A lost PSP response is resolved with exactly one charge (tested: PSP charges, response lost, lookup finds it,
  one PSP transaction, one reply event).
- ➕ A PSP outage never declines anyone: payments wait, are visible, and complete when the PSP is back.
- ➕ A booking is never confirmed unpaid nor failed while holding money, enforced in two places.
- ➖ A booking can stay in `CHARGING` for as long as payment-service is down. Supplier holds may expire meanwhile;
  the confirm step then fails and compensation refunds the customer. Visible via the saga list, and alertable.
- ➖ Blocking retries on the reply/command listeners stall one partition for up to ~30 s on a persistent error.

## How to defend it
> "I never turn 'I don't know' into a decision about money. A PSP timeout leaves the payment pending; the next
> attempt asks the PSP by idempotency key before it would ever charge, and the saga has no deadline while a charge
> may be in flight. The listener only records the work; the PSP call happens after commit, outside any transaction,
> under a lease, and the outcome plus the reply event commit together through the outbox. The test that proves it
> makes the PSP charge and then lose the response: one PSP transaction, one reply."
