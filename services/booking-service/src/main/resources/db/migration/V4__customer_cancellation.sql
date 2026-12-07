-- Phase 5: customers cancel CONFIRMED bookings (ADR-0018: saga CANCELLING -> CANCELLED, partial refund, release).

-- 1. The quote is fixed when the cancellation is requested and stored with the booking: the refund, the
--    BookingCancelled event and the ledger all use these numbers, however long the saga takes to finish.
ALTER TABLE booking
    ADD COLUMN cancellation_reason        TEXT,
    ADD COLUMN cancellation_date          DATE,
    ADD COLUMN cancellation_penalty_minor BIGINT,
    ADD COLUMN cancellation_refund_minor  BIGINT,
    ADD CONSTRAINT booking_cancellation_complete CHECK (
        (cancellation_date IS NULL AND cancellation_reason IS NULL
            AND cancellation_penalty_minor IS NULL AND cancellation_refund_minor IS NULL)
        OR (cancellation_date IS NOT NULL AND cancellation_reason IS NOT NULL
            AND cancellation_penalty_minor >= 0 AND cancellation_refund_minor >= 0
            AND cancellation_refund_minor <= total_sell_minor)),
    ADD CONSTRAINT booking_cancelling_has_quote CHECK (status NOT IN ('CANCELLING', 'CANCELLED')
        OR cancellation_date IS NOT NULL),
    -- money rule for cancellations, also in the database: CANCELLED means the refund is done (or there is none)
    ADD CONSTRAINT booking_cancelled_is_settled CHECK (status <> 'CANCELLED'
        OR payment_status = 'REFUNDED' OR (payment_status = 'CAPTURED' AND cancellation_refund_minor = 0));

ALTER TABLE booking_line
    ADD COLUMN cancellation_penalty_minor BIGINT CHECK (cancellation_penalty_minor >= 0),
    ADD COLUMN free_cancellation_deadline DATE;

-- 2. Saga: the confirmed booking's saga is reopened for the cancellation.
ALTER TABLE saga_instance DROP CONSTRAINT saga_status_valid;
ALTER TABLE saga_instance ADD CONSTRAINT saga_status_valid CHECK (status IN
    ('STARTED', 'RESERVING', 'CHARGING', 'CONFIRMING', 'COMPLETED', 'COMPENSATING', 'COMPENSATED',
     'CANCELLING', 'CANCELLED', 'NEEDS_ATTENTION'));

DROP INDEX saga_due_idx;
CREATE INDEX saga_due_idx ON saga_instance (next_attempt_at)
    WHERE status IN ('STARTED', 'RESERVING', 'CHARGING', 'CONFIRMING', 'COMPENSATING', 'CANCELLING');

-- 3. Customers list their own bookings (X-Customer-Id from the gateway).
CREATE INDEX booking_customer_idx ON booking (customer_id, created_at DESC);
