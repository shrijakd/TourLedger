# ADR-0015: Double-entry ledger: append-only, balance enforced by the database, business keys, daily reconciliation

- **Status:** Accepted
- **Date:** 2026-12-06

## Context
The ledger is the agency's book of record: what customers paid, what is owed to which supplier, what was paid out.
It is fed by events from two independent topics (booking, payment), which arrive at least once and in no particular
order relative to each other. Finance must be able to trust it without trusting every line of code that writes it,
and must be able to prove it agrees with the payment provider.

## Decision
1. **Double entry with signed minor units.** A journal entry has ≥ 2 postings; a posting is `(account, amount_minor,
   currency, supplier_id?)` with debit positive and credit negative, so "balanced" is `SUM(amount_minor) = 0` per
   entry and currency. Chart of accounts: 1000 Cash, 2000 Supplier payables (sub-ledger by `supplier_id`),
   2100 Customer deposits, 4000 Revenue, 5000 Cost of sales.
2. **The database enforces the invariants**, not only the code:
   - a **deferred constraint trigger** checks at COMMIT that every entry has ≥ 2 postings and balances per currency
     (deferred, so postings can be inserted one by one inside the transaction);
   - **append-only triggers** reject `UPDATE`, `DELETE` and `TRUNCATE` on `journal_entry` and `posting`. A
     correction is a reversing entry. The domain (`JournalEntry`) checks the same rules first for clear errors.
3. **Idempotent by business key.** Each entry has a unique `source_key` naming the fact: `PaymentCaptured:<paymentId>`,
   `PaymentRefunded:<refundId>`, `BookingConfirmed:<bookingId>`, `SupplierPayout:<payoutId>`. Insert is
   `ON CONFLICT DO NOTHING`; a duplicate changes nothing. This is stronger than deduplicating on `eventId`: a fact
   re-published under a new eventId (replay, producer bug) is still booked once.
4. **Every rule balances on its own** (see domain-model §6), so entries can arrive in any order. That allows
   **non-blocking retry topics** (ADR-0013) for both consumers. Customer deposits for a booking may be briefly
   negative if `BookingConfirmed` overtakes `PaymentCaptured`; the ledger as a whole always balances.
5. **Business date = UTC date of the fact** (`metadata.occurredAt`, which payment-service sets to the capture time).
   payment-service's settlement report uses the same timestamps, so both sides cut days identically.
6. **Daily reconciliation** of a business date: (a) trial balance per currency must be zero; (b) every cash posting
   with a PSP reference is matched against `GET /api/v1/reports/settlements?date=` from payment-service by reference
   and signed amount: `MISSING_IN_LEDGER`, `MISSING_IN_PAYMENTS`, `AMOUNT_MISMATCH`. Every run is stored with its
   discrepancies and announced with `ReconciliationCompleted` (outbox). If the report cannot be fetched the run
   fails (HTTP 502): "could not compare" is never reported as "balanced".
7. **Supplier payouts** pay all unpaid obligations per supplier and currency in one transaction under a Postgres
   advisory lock: payout row, `Dr 2000 / Cr 1000` entry, obligations marked paid, `SupplierPayoutCompleted` event.
   The **value date is the next working day in the supplier's country** (`WorkingDayCalendar` from the shared
   kernel, holidays from config); the supplier country travels on `BookingLine.supplierCountry`, an optional field
   added in Phase 4 (FULL_TRANSITIVE compatible).

## Alternatives considered
| Option | Why not |
|---|---|
| Balance checked in application code only | One bug, one hotfix script or one new writer away from unbalanced books. The DB is the last line that everybody passes through. |
| `debit`/`credit` columns | Two nullable columns and a CHECK that exactly one is set; the sum check becomes `SUM(debit) - SUM(credit)`. One signed column is simpler and maps 1:1 to `Money`. |
| Dedupe on `eventId` (`processed_event`) | Misses the same fact under a new eventId. The business key covers both. |
| Mutable balances table updated per posting | Fast reads, but a second source of truth that can drift and needs row locks on hot accounts. Balances are `SUM`s over postings (indexed); a snapshot table can come later if reads need it. |
| Event-sourced ledger in Kafka | The ledger needs relational constraints and ad-hoc queries (reconciliation, audits). Postgres gives both; Kafka stays the transport. |
| ShedLock for the payout job | An advisory lock inside the payout transaction gives the same guarantee without another table or library, and also protects the manual `POST /payouts/run`. |

## Consequences
- ➕ It is impossible to commit an unbalanced or rewritten entry (tested directly against the database).
- ➕ Redelivered or re-published events never double-book (tested).
- ➕ Disagreements with the payment side are found per day, per PSP reference, with a stored audit trail.
- ➖ Revenue is recognised at confirmation, not at departure (deferred revenue is a known simplification).
- ➖ Reconciliation compares with payment-service, which stands in for the PSP's own settlement file. In production
  the source would be the PSP report; the port (`SettlementSource`) stays the same.
- ➖ Payout policy is "pay everything owed"; real contracts (net 30, after service date) would filter obligations.

## How to defend it
> "Every entry balances and the database proves it: a deferred trigger checks the sum at commit, and the journal is
> append-only, so corrections are reversing entries and the history survives. Each entry has a business key, so a
> duplicate or replayed event can't post twice. Because each rule balances on its own, the order of events from the
> two topics doesn't matter. Every day I reconcile the ledger's cash movements against the payment side by PSP
> reference, and if I can't fetch the report I fail loudly instead of saying 'balanced'."
