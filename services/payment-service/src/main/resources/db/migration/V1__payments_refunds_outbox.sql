-- payment-service schema (ADR-0014). Money is BIGINT minor units + ISO currency (ADR-0008).

-- One row per ChargeCustomer command. The idempotency key ('<sagaId>:charge') is the business key: a redelivered
-- command finds its row and does nothing. It is also the key sent to the PSP, so a retried PSP call can never
-- create a second charge.
CREATE TABLE payment (
    id                   UUID         PRIMARY KEY,
    idempotency_key      VARCHAR(200) NOT NULL UNIQUE,
    request_fingerprint  CHAR(64)     NOT NULL,          -- SHA-256 of the command: same key + other content = reuse
    booking_id           UUID         NOT NULL,
    customer_id          VARCHAR(64)  NOT NULL,
    amount_minor         BIGINT       NOT NULL,
    currency             CHAR(3)      NOT NULL,
    payment_method_token VARCHAR(128) NOT NULL,
    status               VARCHAR(16)  NOT NULL,
    psp_reference        VARCHAR(64),
    decline_code         VARCHAR(64),
    attempts             INT          NOT NULL DEFAULT 0, -- PSP calls (or status lookups) made so far
    next_attempt_at      TIMESTAMPTZ  NOT NULL,           -- lease / retry time for the processor
    last_error           TEXT,                            -- set while the outcome is UNKNOWN
    correlation_id       VARCHAR(64)  NOT NULL,           -- sagaId, copied to the reply event
    causation_id         VARCHAR(64)  NOT NULL,           -- eventId of the command
    captured_at          TIMESTAMPTZ,                     -- settlement date of the charge (stays set after a refund)
    completed_at         TIMESTAMPTZ,
    version              BIGINT       NOT NULL,
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT payment_status_valid CHECK (status IN ('PENDING', 'CAPTURED', 'DECLINED', 'REFUNDED')),
    CONSTRAINT payment_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT payment_captured_has_reference
        CHECK (status NOT IN ('CAPTURED', 'REFUNDED') OR (psp_reference IS NOT NULL AND captured_at IS NOT NULL)),
    CONSTRAINT payment_declined_has_code CHECK (status <> 'DECLINED' OR decline_code IS NOT NULL)
);

-- Second line of defence against double charges: whatever the idempotency key says, a booking has at most one
-- charge that is pending or took money. A declined charge does not count (a new attempt may follow).
CREATE UNIQUE INDEX payment_one_live_charge_per_booking ON payment (booking_id) WHERE status <> 'DECLINED';
CREATE INDEX payment_due_idx ON payment (next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX payment_captured_at_idx ON payment (captured_at) WHERE captured_at IS NOT NULL;

-- One row per RefundPayment command ('<sagaId>:refund'). Full refunds only for now; the table allows several per
-- payment so partial refunds (cancellation with a supplier penalty, Phase 5) need no schema change.
CREATE TABLE refund (
    id                   UUID         PRIMARY KEY,
    idempotency_key      VARCHAR(200) NOT NULL UNIQUE,
    request_fingerprint  CHAR(64)     NOT NULL,
    payment_id           UUID         NOT NULL REFERENCES payment (id),
    booking_id           UUID         NOT NULL,
    amount_minor         BIGINT       NOT NULL,
    currency             CHAR(3)      NOT NULL,
    reason               VARCHAR(255) NOT NULL,
    status               VARCHAR(16)  NOT NULL,
    psp_reference        VARCHAR(64),
    attempts             INT          NOT NULL DEFAULT 0,
    next_attempt_at      TIMESTAMPTZ  NOT NULL,
    last_error           TEXT,
    correlation_id       VARCHAR(64)  NOT NULL,
    causation_id         VARCHAR(64)  NOT NULL,
    completed_at         TIMESTAMPTZ,
    version              BIGINT       NOT NULL,
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT refund_status_valid CHECK (status IN ('PENDING', 'SUCCEEDED')),
    CONSTRAINT refund_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT refund_succeeded_has_reference
        CHECK (status <> 'SUCCEEDED' OR (psp_reference IS NOT NULL AND completed_at IS NOT NULL))
);
CREATE INDEX refund_payment_idx ON refund (payment_id);
CREATE INDEX refund_due_idx ON refund (next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX refund_completed_at_idx ON refund (completed_at) WHERE status = 'SUCCEEDED';

-- The simulated payment provider's own book of record. In production this is the PSP's database, not ours: it is
-- here so the demo can lose a response AFTER the PSP has taken the money (the case that causes double charges).
-- Nothing outside adapter/out/psp reads it.
CREATE TABLE psp_simulator_transaction (
    idempotency_key VARCHAR(200) PRIMARY KEY,
    kind            VARCHAR(8)   NOT NULL,
    psp_reference   VARCHAR(64)  NOT NULL UNIQUE,
    outcome         VARCHAR(16)  NOT NULL,
    decline_code    VARCHAR(64),
    amount_minor    BIGINT       NOT NULL,
    currency        CHAR(3)      NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT psp_kind_valid CHECK (kind IN ('CHARGE', 'REFUND')),
    CONSTRAINT psp_outcome_valid CHECK (outcome IN ('CAPTURED', 'DECLINED', 'REFUNDED'))
);

-- Dead letters (libs/messaging DeadLetterStore).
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

-- Transactional outbox (ADR-0002), same layout as booking-service. aggregate_id = bookingId = Kafka key, so the
-- saga sees the replies of one booking in order.
CREATE TABLE outbox (
    id             UUID         PRIMARY KEY,
    aggregate_type VARCHAR(64)  NOT NULL,
    aggregate_id   VARCHAR(64)  NOT NULL,
    event_type     VARCHAR(128) NOT NULL,
    topic          VARCHAR(255) NOT NULL,
    payload        BYTEA        NOT NULL,
    traceparent    VARCHAR(55),
    tracestate     VARCHAR(512),
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX outbox_created_idx ON outbox (created_at);

CREATE PUBLICATION payment_outbox_pub FOR TABLE outbox;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'debezium') THEN
        GRANT SELECT ON outbox TO debezium;
    END IF;
END
$$;
