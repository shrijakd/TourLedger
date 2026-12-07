-- Phase 3: compensation executor + transactional outbox.

-- 1. Saga: keep the reason the booking failed apart from last_error (which every retry overwrites).
ALTER TABLE saga_instance ADD COLUMN compensation_reason TEXT;

-- The recovery worker now also resumes compensations.
DROP INDEX saga_due_idx;
CREATE INDEX saga_due_idx ON saga_instance (next_attempt_at)
    WHERE status IN ('STARTED', 'RESERVING', 'CONFIRMING', 'COMPENSATING');

-- Operators list sagas that need a human.
CREATE INDEX saga_attention_idx ON saga_instance (updated_at) WHERE status = 'NEEDS_ATTENTION';

-- 2. Transactional outbox (ADR-0002). A row is inserted in the SAME transaction as the state change it describes;
-- Debezium tails the WAL for this table only and routes each row to `topic`, keyed by `aggregate_id`.
CREATE TABLE outbox (
    id             UUID         PRIMARY KEY,          -- = metadata.eventId (consumer idempotency key)
    aggregate_type VARCHAR(64)  NOT NULL,             -- Booking
    aggregate_id   VARCHAR(64)  NOT NULL,             -- Kafka message key (bookingId): per-booking ordering
    event_type     VARCHAR(128) NOT NULL,             -- BookingConfirmed ...
    topic          VARCHAR(255) NOT NULL,             -- destination topic (EventRouter route.by.field)
    payload        BYTEA        NOT NULL,             -- Avro, Confluent wire format (magic byte + schema id + body)
    traceparent    VARCHAR(55),                       -- W3C trace context, filled from Phase 6
    tracestate     VARCHAR(512),
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- Retention job deletes by age; rows are never deleted in the business transaction (keeps them for audit/replay).
CREATE INDEX outbox_created_idx ON outbox (created_at);

-- Debezium captures ONLY this table. publication.autocreate.mode=disabled in the connector, so the service owns it.
CREATE PUBLICATION booking_outbox_pub FOR TABLE outbox;

-- The debezium role exists in docker compose / production, not in every test database.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'debezium') THEN
        GRANT SELECT ON outbox TO debezium;
    END IF;
END
$$;
