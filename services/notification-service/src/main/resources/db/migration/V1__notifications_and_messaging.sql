-- Contact details per customer (stand-in for a CRM lookup). A missing contact is a RETRYABLE failure:
-- the customer record may simply not have been synced yet.
CREATE TABLE customer_contact (
    customer_id  VARCHAR(64)  PRIMARY KEY,
    email        VARCHAR(254) NOT NULL,
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);

INSERT INTO customer_contact (customer_id, email) VALUES ('agency-42', 'bookings@agency42.example');

-- One row per message to send. Written by the Kafka consumer (in the same TX as processed_event), sent later by
-- the dispatcher: the email provider is never called inside the consumer's transaction.
CREATE TABLE notification (
    id               UUID         PRIMARY KEY,           -- also the idempotency key sent to the email provider
    source_event_id  UUID         NOT NULL,
    booking_id       UUID         NOT NULL,
    customer_id      VARCHAR(64)  NOT NULL,
    recipient        VARCHAR(254) NOT NULL,
    type             VARCHAR(32)  NOT NULL,
    subject          VARCHAR(255) NOT NULL,
    body             TEXT         NOT NULL,
    status           VARCHAR(16)  NOT NULL,
    attempts         INT          NOT NULL DEFAULT 0,
    next_attempt_at  TIMESTAMPTZ  NOT NULL,             -- dispatcher lease / retry time
    last_error       TEXT,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    sent_at          TIMESTAMPTZ,
    CONSTRAINT notification_status_valid CHECK (status IN ('PENDING', 'SENT', 'FAILED')),
    CONSTRAINT notification_one_per_event UNIQUE (source_event_id, type)   -- second line of defence
);
CREATE INDEX notification_booking_idx ON notification (booking_id);
CREATE INDEX notification_due_idx ON notification (next_attempt_at) WHERE status = 'PENDING';

-- Idempotent consumer (libs/messaging ProcessedEvents).
CREATE TABLE processed_event (
    event_id     UUID         NOT NULL,
    consumer     VARCHAR(100) NOT NULL,
    processed_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (event_id, consumer)
);
CREATE INDEX processed_event_age_idx ON processed_event (processed_at);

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
