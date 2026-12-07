# Domain Model

This document defines the ubiquitous language, the aggregates of each bounded context, their state machines and
their invariants. The booking model is implemented and tested in Phase 1
(`services/booking-service/src/main/java/com/tourledger/booking/domain/model`). The rest is specified here
and built in its phase.

---

## 1. Ubiquitous language

| Term | Meaning |
|---|---|
| **Tour** | A group-tour itinerary (code, dates) made of ordered **city segments**. |
| **City segment** | One stop: city, country, arrival date, departure date. A departure day may equal the next segment's arrival day. |
| **Supplier** | A third party delivering a service. 10 types: HOTEL, GUIDE, COACH, FLIGHT, TRAIN, RESTAURANT, ENTRANCE, TRANSFER, FERRY, ACTIVITY. |
| **Booking** | A customer's request to buy a set of supplier services for one tour. All or nothing. |
| **Booking line** | One supplier service inside a booking (e.g. 20 double rooms, Hotel X, 3 May). |
| **Hold** | Temporary reservation at a supplier with an expiry (TTL). In the trade: an "option". |
| **Confirmation** | Supplier's firm commitment, identified by a **supplier reference**. From here on cancellation costs follow the policy. |
| **Release** | Cancelling a hold or confirmation at the supplier: the compensating action. |
| **Cancellation policy** | "Free until *N* working days before service; *P*% penalty afterwards; 100% from the service day (no-show)". |
| **Working day** | A day that is neither a weekend day nor a public holiday **in the supplier's country**. |
| **Saga** | The long-running process that drives a booking through hold → charge → confirm, or compensates. |
| **Payout** | A payment from the agency to a supplier, settling supplier payables. |
| **Reconciliation** | Daily proof that ledger cash movements equal payment-service captures/refunds and that the trial balance is zero. |

---

## 2. Bounded contexts

```mermaid
flowchart LR
    subgraph Booking[Booking context: booking-service]
        Tour --> CitySegment
        Booking --> BookingLine
        SagaInstance
    end
    subgraph Supply[Supply context: supplier-service]
        Inventory
        Hold
    end
    subgraph Payments[Payments context: payment-service]
        Payment
        IdempotencyRecord
    end
    subgraph Accounting[Accounting context: ledger-service]
        Account
        JournalEntry --> Posting
        Payout
    end
    Booking -- "hold / confirm / release (HTTP)" --> Supply
    Booking -- "ChargeCustomer / RefundPayment (Kafka)" --> Payments
    Payments -- "PaymentCaptured ... (Kafka)" --> Booking
    Booking -- "BookingConfirmed ... (Kafka)" --> Accounting
    Payments -- "PaymentCaptured ... (Kafka)" --> Accounting
```

**Shared kernel** (`libs/shared-kernel`): `Money` and `WorkingDayCalendar` only. Both are small, stable and have no
dependencies. Everything else is owned by exactly one context. See [ADR-0005](adr/0005-hexagonal-architecture.md).

---

## 3. Booking context (implemented in Phase 1)

### 3.1 Aggregates

```mermaid
classDiagram
    class Tour {
        TourId id
        String code
        LocalDate startDate
        LocalDate endDate
        List~CitySegment~ segments
        +segment(SegmentId) Optional
    }
    class CitySegment {
        SegmentId id
        String city
        String countryCode
        LocalDate startDate
        LocalDate endDate
    }
    class Booking {
        BookingId id
        TourId tourId
        CustomerId customerId
        BookingStatus status
        long version
        +request(...)$ Booking
        +markHoldRequested(LineId)
        +markHoldSucceeded(LineId, holdRef)
        +markHoldRejected(LineId, reason)
        +markLineConfirmed(LineId, supplierRef)
        +markLineReleased(LineId)
        +confirm()
        +fail(reason)
        +requestCancellation(reason, quote)
        +cancellationRefundDue() bool
        +completeCancellation()
        +quoteCancellation(date, calendars) CancellationQuote
    }
    class BookingLine {
        LineId id
        SupplierType supplierType
        String supplierId
        String supplierCountry
        LocalDate serviceDate
        int quantity
        Money unitCost
        Money unitSellPrice
        CancellationPolicy policy
        LineStatus status
    }
    class CancellationPolicy {
        int freeCancellationWorkingDays
        int penaltyPercentAfterDeadline
        +deadline(serviceDate, calendar) LocalDate
        +penaltyFor(cost, serviceDate, cancelDate, calendar) Money
    }
    Tour "1" *-- "1..*" CitySegment
    Booking "1" *-- "1..200" BookingLine
    BookingLine --> CancellationPolicy
    Booking ..> Tour : validated against
```

`Tour` and `Booking` are **separate aggregates**: a booking references a tour by id. Updating a tour's description
must not lock or conflict with the hundreds of bookings for that tour.

### 3.2 Booking status (business view)

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> CONFIRMED: every line CONFIRMED
    PENDING --> FAILED: no line holds anything any more
    CONFIRMED --> CANCELLING: customer cancels
    CANCELLING --> CANCELLED: every line RELEASED
    FAILED --> [*]
    CANCELLED --> [*]
```

### 3.3 Line status

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> HOLD_REQUESTED: hold call sent
    HOLD_REQUESTED --> HELD: supplier OK
    HOLD_REQUESTED --> REJECTED: supplier definitively refused
    HOLD_REQUESTED --> RELEASED: compensated (outcome was unknown)
    HELD --> CONFIRMED
    HELD --> RELEASED
    CONFIRMED --> RELEASED
    REJECTED --> [*]
    RELEASED --> [*]
```

**Why `HOLD_REQUESTED` exists:** a timeout is *not* a failure. When a hold call times out, the supplier may have
created the hold. The line remains "possibly held" until a release is confirmed. Modelling this state explicitly
is what stops phantom bookings: inventory held at a supplier that we have forgotten about.

### 3.4 Invariants (enforced in code, covered by `BookingTest`)

1. A booking has 1..200 lines; every line belongs to a segment of the booked tour, and its service date falls within
   that segment.
2. All prices and costs of one booking share a single currency.
3. `confirm()` only if **every** line is `CONFIRMED`.
4. `fail()` only if **no** line is `HOLD_REQUESTED`, `HELD` or `CONFIRMED`.
   **Invariants 3 and 4 together are guarantee G1, "no partial bookings".**
5. Forward transitions (hold, confirm) only while the booking is `PENDING`; releases only while `PENDING` (failing)
   or `CANCELLING`.
6. `requestCancellation(reason, quote)` only from `CONFIRMED`, with a quote that covers every line and never refunds
   more than the sell price. The quote is stored with the booking (Phase 5).
   `completeCancellation()` only after every line is released **and** the money is settled: payment `REFUNDED`, or
   still `CAPTURED` when the refund is 0. The same rule is a DB `CHECK` (`booking_cancelled_is_settled`).
7. Line and booking state machines reject illegal transitions (`IllegalStateTransitionException`).
8. Optimistic concurrency: `version` is incremented on every persisted change (`UPDATE ... WHERE version = ?` in the JDBC adapter, ADR-0010).

### 3.5 Cancellation deadlines on working days

The deadline is computed **per line, in the supplier's country calendar**:

```
deadline = serviceDate minus N working days      (WorkingDayCalendar.minusWorkingDays)
cancel on or before deadline       → 0 %
cancel after deadline, before day  → policy %
cancel on/after service day        → 100 % (no-show)
```

Worked example (tested in `BookingTest.Cancellation`). Tour Paris 3–6 May 2027, Brussels 6–8 May 2027. In this
example France also has a closure on Thu 29 Apr, and 6 May is Ascension Day in both countries.

| Line | Service date | Policy | Deadline | Penalty if cancelled Wed 28 Apr |
|---|---|---|---|---|
| Hotel Paris, 20 rooms × €100 | Mon 3 May | 3 WD, then 50 % | **Tue 27 Apr** (Fri 30 = 1, Thu 29 holiday, Wed 28 = 2, Tue 27 = 3) | €1,000.00 |
| Coach Paris | Tue 4 May | 1 WD, then 100 % | Mon 3 May | €0 |
| Guide Brussels | Fri 7 May | 2 WD, then 100 % | **Tue 4 May** (Thu 6 Ascension skipped) | €0 |

The booking's free-cancellation deadline is the **earliest** line deadline (27 Apr). Penalties are passed through at
cost, so the customer refund is `sell price − supplier penalties` = €3,900 − €1,000 = **€2,900**.

**Phase 5: cancelling for real.** `POST /api/v1/bookings/{id}/cancellation` fixes this quote for the UTC date of the
request, stores it, and the saga refunds `customerRefund` (partial refund, key `<sagaId>:cancel-refund`) and releases
every line (ADR-0018). `BookingCancelled` carries each line's cost and penalty, so the ledger can reverse exactly
what is no longer owed.

Weekends are configurable per country (Fri–Sat in Israel, for example), so the calendar is
`WorkingDayCalendar.of(weekendDays, holidays)`, not a hard-coded Saturday/Sunday.

---

## 4. Supply context (supplier-service, Phase 2)

| Concept | Notes |
|---|---|
| `Inventory(supplierId, productCode, date, total, held, confirmed, version)` | One row per product per day. `available = total − held − confirmed`. Updated with **optimistic locking** (version column) plus a DB `CHECK (held + confirmed <= capacity)`: two concurrent holds on the last unit cannot both succeed. |
| `Hold(holdId, idempotencyKey UNIQUE, lines, status, expiresAt)` | Statuses: HELD → CONFIRMED / RELEASED / EXPIRED. Same idempotency key → same hold returned (HTTP 200 instead of 201). |
| Expiry sweeper | Releases holds past `expiresAt`: the safety net under the saga. |
| Fault injection | Per supplier type: latency distribution, error rate, timeout rate, and *"commit then drop the response"* (the nastiest real-world failure). |

Why optimistic rather than pessimistic locking: contention is per product-day and usually low. Optimistic locking
needs no lock held across a network round trip and scales with reads. Under heavy contention (a flash sale) it
degrades into retries; that is measured in Phase 7, and the alternative (an atomic
`UPDATE ... SET held = held + :n WHERE available >= :n`) is documented there.

---

## 5. Payments context (payment-service, Phase 4)

Two aggregates, both created by saga commands from Kafka ([ADR-0014](adr/0014-payment-step-and-unknown-outcomes.md)):

```mermaid
stateDiagram-v2
    [*] --> PENDING: ChargeCustomer recorded (key + fingerprint stored)
    PENDING --> PENDING: PSP failed / timed out<br/>(outcome unknown: back off, then LOOK UP by key)
    PENDING --> CAPTURED: PSP captured (call or lookup)
    PENDING --> DECLINED: PSP declined (call or lookup)
    CAPTURED --> REFUNDED: RefundPayment succeeded (full refund)
```

- **Payment**: one per `ChargeCustomer`; `idempotency_key` (`<sagaId>:charge`) is unique and is also the key sent to
  the PSP. A request fingerprint (SHA-256 of booking, customer, amount, token) separates a **duplicate** (same key,
  same content: no-op) from **key reuse** (same key, other content: rejected, dead-lettered).
- **Refund**: one per `RefundPayment` (`<sagaId>:refund`), `PENDING → SUCCEEDED`. Only captured money can be
  refunded, in its currency, up to the captured amount. A full refund moves the payment to `REFUNDED`.
- `PENDING` covers both "not sent yet" and "sent, outcome unknown". Both are resolved the same way: ask the PSP by
  key first, charge (with the same key) only if it has never seen it. Nothing is declined on a guess.
- One live (non-declined) charge per booking, enforced by a partial unique index.
- Settlement report (`GET /api/v1/reports/settlements?date=`): every capture (by `captured_at`) and completed refund
  of a UTC day, with PSP references. A refunded payment still appears as a CHARGE on its capture day.

---

## 6. Accounting context (ledger-service, Phase 4)

See [ADR-0015](adr/0015-double-entry-ledger.md).

### Chart of accounts (simplified, agency perspective)

| Code | Account | Type |
|---|---|---|
| 1000 | Cash (PSP clearing / bank) | Asset |
| 2000 | Supplier payables (sub-ledger per supplier) | Liability |
| 2100 | Customer deposits | Liability |
| 4000 | Tour revenue | Income |
| 5000 | Cost of sales (supplier costs) | Expense |

### Postings per fact (signed minor units: debit +, credit −; every entry sums to zero per currency)

| Fact (source key) | Debit | Credit |
|---|---|---|
| `PaymentCaptured:<paymentId>` (amount A) | 1000 Cash A | 2100 Customer deposits A |
| `BookingConfirmed:<bookingId>` (sell S, cost C per supplier) | 2100 Customer deposits S · 5000 Cost of sales C | 4000 Revenue S · 2000 Payables[supplier] C |
| `PaymentRefunded:<refundId>` (R) | 2100 Customer deposits R | 1000 Cash R |
| `BookingCancelled:<bookingId>` (refund R; per supplier cost C, penalty P) | 4000 Revenue R · 2000 Payables[supplier] (C − P) | 2100 Customer deposits R · 5000 Cost of sales (C − P) |
| `SupplierPayout:<payoutId>` (P) | 2000 Payables[supplier] P | 1000 Cash P |

Invariants, enforced by `JournalEntry` **and** by database triggers:
- ≥ 2 postings per entry, balanced per currency (deferred constraint trigger, checked at commit);
- append-only: `UPDATE`/`DELETE`/`TRUNCATE` on `journal_entry`/`posting` are rejected; corrections are reversing
  entries;
- one entry per `source_key` (the business fact), so a redelivered or re-published event cannot post twice.

Each rule balances on its own, so entries from the two topics may arrive in any order. Business date = UTC date of
the fact's `occurredAt`.

*Simplification:* revenue is recognised at confirmation. A production system recognises tour revenue at departure
date (deferred revenue). Called out here so it can be explained rather than discovered.

Worked example (Phase 5): sold €1,000, hotel cost €400 with a €100 penalty, coach cost €200 cancelled in time.
Capture +1000 cash; confirmation; cancellation reverses €900 revenue and €300 + €200 payables; refund −900 cash.
Result for the booking: cash €100, revenue €100, cost €100, deposits 0, hotel still owed €100 (its penalty).

### Payouts
Supplier obligations are **signed rows**: `BOOKING` (positive, from the confirmation) and, from Phase 5,
`CANCELLATION` (negative, from a cancellation). Nothing is updated. A payout run pays the **net** per supplier and
currency (one transaction, advisory lock); a net ≤ 0 is not paid and is set off against the supplier's next bookings,
which covers "cancelled after we already paid". Its **value date is
the next working day in the supplier's country** (`WorkingDayCalendar.nextWorkingDayOnOrAfter`, holidays from
`tourledger.calendars`), the same shared-kernel calendar as cancellation deadlines. The country comes from
`BookingLine.supplierCountry`.

### Reconciliation (per UTC business date)
1. Trial balance per currency must be zero.
2. Ledger cash postings with a PSP reference are matched to payment-service's settlement report by reference and
   signed amount (charge +, refund −): `MISSING_IN_LEDGER`, `MISSING_IN_PAYMENTS`, `AMOUNT_MISMATCH`.
3. The run and its discrepancies are stored; `ReconciliationCompleted` is published. An unreachable report fails
   the run (502), it is never reported as balanced.
