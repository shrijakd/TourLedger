-- Phase 4: the saga charges the customer (CHARGING step) and consumes payment-service replies.

-- 1. Booking: where the customer's money is (see PaymentState). payment-service owns the payment itself.
ALTER TABLE booking
    ADD COLUMN payment_method_token VARCHAR(128),                       -- opaque PSP token; NULL for pre-Phase-4 rows
    ADD COLUMN payment_status       VARCHAR(20) NOT NULL DEFAULT 'NOT_REQUESTED',
    ADD COLUMN payment_id           UUID,
    ADD COLUMN payment_decline_code VARCHAR(64),
    ADD CONSTRAINT booking_payment_status_valid CHECK (payment_status IN
        ('NOT_REQUESTED', 'CHARGE_REQUESTED', 'CAPTURED', 'DECLINED', 'REFUND_REQUESTED', 'REFUNDED')),
    -- the no-partial-booking rule for money, also in the database: FAILED never keeps customer money
    ADD CONSTRAINT booking_failed_holds_no_money CHECK (status <> 'FAILED'
        OR payment_status IN ('NOT_REQUESTED', 'DECLINED', 'REFUNDED')),
    ADD CONSTRAINT booking_confirmed_is_paid CHECK (status <> 'CONFIRMED' OR payment_status <> 'NOT_REQUESTED');

-- 2. Saga: new step between RESERVING and CONFIRMING.
ALTER TABLE saga_instance DROP CONSTRAINT saga_status_valid;
ALTER TABLE saga_instance ADD CONSTRAINT saga_status_valid CHECK (status IN
    ('STARTED', 'RESERVING', 'CHARGING', 'CONFIRMING', 'COMPLETED', 'COMPENSATING', 'COMPENSATED', 'NEEDS_ATTENTION'));

DROP INDEX saga_due_idx;
CREATE INDEX saga_due_idx ON saga_instance (next_attempt_at)
    WHERE status IN ('STARTED', 'RESERVING', 'CHARGING', 'CONFIRMING', 'COMPENSATING');

-- 3. booking-service is now a Kafka consumer (tourledger.payment.events): libs/messaging tables.
CREATE TABLE processed_event (
    event_id     UUID         NOT NULL,
    consumer     VARCHAR(100) NOT NULL,
    processed_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (event_id, consumer)
);
CREATE INDEX processed_event_age_idx ON processed_event (processed_at);

CREATE TABLE dead_letter (
    id            UUID         PRIMARY KEY,
    consumer      VARCHAR(100) NOT NULL,
    source_topic  VARCHAR(255) NOT NULL,
    dlt_topic     VARCHAR(255) NOT NULL,
    dlt_partition INT          NOT NULL,
    dlt_offset    BIGINT       NOT NULL,
    message_key   VARCHAR(255),
    payload       BYTEA,
    headers       JSONB        NOT NULL DEFAULT '{}',
    event_id      VARCHAR(64),
    event_type    VARCHAR(128),
    error_class   VARCHAR(255),
    error_message TEXT,
    status        VARCHAR(16)  NOT NULL,
    failed_at     TIMESTAMPTZ  NOT NULL,
    replayed_at   TIMESTAMPTZ,
    replay_count  INT          NOT NULL DEFAULT 0,
    replay_of     UUID,
    note          TEXT,
    CONSTRAINT dead_letter_status_valid CHECK (status IN ('PARKED', 'REPLAYED', 'DISCARDED')),
    UNIQUE (dlt_topic, dlt_partition, dlt_offset)
);
CREATE INDEX dead_letter_status_idx ON dead_letter (status, failed_at);
