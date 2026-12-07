# ADR-0018: Customer cancellation: quote fixed at request, the booking's saga reopened, partial refund, ledger reversal

- **Status:** Accepted (extends [ADR-0012](0012-compensation-semantics.md), [ADR-0014](0014-payment-step-and-unknown-outcomes.md), [ADR-0015](0015-double-entry-ledger.md))
- **Date:** 2026-12-06

## Context
A CONFIRMED booking can be cancelled by the customer. Each supplier line has its own cancellation policy
(free until N working days before service, in the supplier's country calendar, then a penalty percentage). Phase 2
already computes a quote. Cancelling has to:

- give the customer back the sell price minus the supplier penalties;
- release every supplier line;
- book the ledger consequences;
- tell the customer;

all with the same guarantees as booking: nothing half-done, nothing twice, money never lost.

## Decision
1. **The quote is fixed when the cancellation is requested** (UTC date of the request) and stored with the booking:
   - booking columns for the reason, date, total penalty and refund;
   - the per-line penalty and deadline.

   The refund command, the `BookingCancelled` event and the ledger all use these stored numbers, so they never
   disagree, even if the saga finishes days later when penalties would be higher. DB constraints check the quote is
   complete and that `refund <= sell price`.
2. **The booking's own saga is reopened**: `COMPLETED → CANCELLING → CANCELLED`. There is one saga per booking
   (`booking_id UNIQUE`), so the release reuses each line's original hold key `<sagaId>:<lineId>`, which the supplier
   knows. The request transaction moves booking `CONFIRMED → CANCELLING` and saga `COMPLETED → CANCELLING` together;
   the saga runs after commit, and the poller is the safety net.
3. **Same step pattern as compensation** (ADR-0012/0014):
   - TX: if a refund is due, record `REFUND_REQUESTED` and put `RefundPayment` in the outbox. The amount is
     `customerRefund` and the key is `<sagaId>:cancel-refund`, distinct from the compensation key `:refund` because it
     is a different money movement.
   - No TX: release every line in parallel.
   - TX: apply outcomes; wait for `PaymentRefunded`; then `CANCELLED` + `BookingCancelled` in one transaction.

   `CANCELLING` has no deadline (undoing must finish). After N attempts without progress it parks in
   `NEEDS_ATTENTION`; the operator retry resumes it as `CANCELLING` again, not as `COMPENSATING`, recognised by the
   stored reason code `CUSTOMER_CANCELLATION`.
4. **Money invariant extended**, in the aggregate and as a DB `CHECK`: `CANCELLED` requires the payment to be
   `REFUNDED`, or `CAPTURED` with a refund of exactly 0 (the penalties ate the whole price).
5. **Idempotent API.** `POST /bookings/{id}/cancellation` answers 202 with the quote. A repeat answers 202 with the
   stored cancellation (`Idempotent-Replayed: true`) and never sends a second refund. Only `CONFIRMED` bookings can be
   cancelled (409 otherwise). Two concurrent requests: the optimistic lock makes one win; the other is retried once,
   sees `CANCELLING`, and replays.
6. **`BookingCancelled` carries per-line cost and penalty.** New optional Avro fields: `cancellationDate`, and
   `lines` with default `[]` (FULL_TRANSITIVE compatible). With them the ledger entry balances on its own:
   - `Dr 4000 Revenue / Cr 2100 Deposits` for the refund;
   - `Dr 2000 Payable[s] / Cr 5000 Cost of sales` for each supplier's `cost − penalty`.

   With the matching `PaymentRefunded` (`Dr 2100 / Cr 1000`), deposits net to zero, and the penalty stays as revenue
   and cost (passed through at cost).
7. **Supplier obligations become signed.**
   - A cancellation adds a negative `CANCELLATION` obligation next to the original; nothing is updated.
   - Payouts pay the net per supplier and currency. A net ≤ 0 is not paid: the supplier owes us, and it is set off
     against its next bookings.
   - Because the rule needs nothing from the confirmation, a `BookingCancelled` that overtakes its `BookingConfirmed`
     (retry topic) is still booked correctly.
8. **Notification by real e-mail.** notification-service gets an SMTP adapter (Mailpit locally):
   - the notification id is the `Message-ID`, so a re-sent mail is recognisably the same message;
   - JavaMail timeouts are bounded;
   - SMTP failures are retried by the dispatcher;
   - the mail health check is off, so SMTP down does not make the service unready.

## Alternatives considered
| Option | Why not |
|---|---|
| Recompute the quote when the saga finishes | Refund, event and ledger could use different numbers than the customer was shown; penalties grow with time. |
| A new saga instance for the cancellation | Breaks `booking_id UNIQUE`, and the release would need the original saga's keys anyway. Reopening keeps one timeline per booking. |
| Reuse `COMPENSATING` for cancellations | Compensation ends in `FAILED`, refunds everything and refuses a booking that is not `PENDING`. Cancellation ends in `CANCELLED`, refunds partially and starts from `CONFIRMED`. Separate states keep both invariants simple. |
| Reverse the original ledger entries | The journal is append-only (ADR-0015). A new `BOOKING_CANCELLED` entry tells the story: what was booked, and what was taken back. |
| Update the original obligation's amount | Loses history and breaks if it was already paid. Signed rows + net payouts handle "cancelled after payout" naturally. |
| Ledger looks up the original costs instead of the event carrying them | The rule would depend on `BookingConfirmed` having been processed first; across retry topics it may not have been. |

## Consequences
- ➕ Tested end to end:
  - partial refund with its own key;
  - releases with the original hold keys;
  - per-line penalties in the event;
  - an idempotent retry sends no second refund;
  - releases failing until `NEEDS_ATTENTION`, then the operator retry finishes it as a cancellation;
  - ownership checks on the cancel endpoint.
- ➕ Ledger tested for:
  - a cancellation booked twice;
  - a cancellation after the payout (set off against the next payout);
  - a cancellation booked before its confirmation.
- ➕ Fixed a liveness gap on the way. A payment reply that arrived while the same saga was running locally was
  dropped by the runner's de-duplication. If that run was then fenced off by the reply's own update, the saga waited
  out the whole lease (30 s). The runner now remembers the kick and runs once more.
- ➖ The cancellation date is the UTC date of the request; a customer in a far time zone may see "today" differ by a
  day around midnight. Contracts usually define the supplier's local time; that is a policy refinement.
- ➖ Supplier penalties are assumed equal to what we charge the customer (pass-through at cost). A margin on
  penalties would be one more posting pair.

## How to defend it
> "Cancelling is the saga in reverse, with the price frozen at the moment the customer asked. I store the quote with
> the booking, reopen the booking's own saga so the releases reuse the original idempotency keys, refund the partial
> amount with its own key, and only call it CANCELLED when every line is released and the refund is confirmed, which
> the database also checks. The ledger books a new reversing entry that balances on its own, and supplier
> obligations are signed rows, so a cancellation after we've already paid the supplier just nets off their next
> payout."
