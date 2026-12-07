-- ------------------------------------------------------------------ Tours (reference data)
CREATE TABLE tour (
    id          UUID         PRIMARY KEY,
    code        VARCHAR(64)  NOT NULL UNIQUE,
    name        VARCHAR(255) NOT NULL,
    start_date  DATE         NOT NULL,
    end_date    DATE         NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CHECK (end_date >= start_date)
);

CREATE TABLE city_segment (
    id            UUID         PRIMARY KEY,
    tour_id       UUID         NOT NULL REFERENCES tour (id),
    position      INT          NOT NULL,
    city          VARCHAR(128) NOT NULL,
    country_code  CHAR(2)      NOT NULL,
    start_date    DATE         NOT NULL,
    end_date      DATE         NOT NULL,
    UNIQUE (tour_id, position)
);

-- ------------------------------------------------------------------ Booking aggregate
CREATE TABLE booking (
    id               UUID         PRIMARY KEY,
    tour_id          UUID         NOT NULL REFERENCES tour (id),
    customer_id      VARCHAR(64)  NOT NULL,
    status           VARCHAR(16)  NOT NULL,
    failure_reason   TEXT,
    currency         CHAR(3)      NOT NULL,
    total_sell_minor BIGINT       NOT NULL,
    total_cost_minor BIGINT       NOT NULL,
    -- Idempotency of POST /bookings: same key -> same booking, different body -> 422
    request_key      VARCHAR(128) UNIQUE,
    request_hash     CHAR(64),
    version          BIGINT       NOT NULL DEFAULT 0,    -- optimistic locking of the whole aggregate
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT booking_status_valid CHECK (status IN ('PENDING', 'CONFIRMED', 'FAILED', 'CANCELLING', 'CANCELLED'))
);

CREATE TABLE booking_line (
    id                 UUID         PRIMARY KEY,
    booking_id         UUID         NOT NULL REFERENCES booking (id),
    position           INT          NOT NULL,
    segment_id         UUID         NOT NULL,
    supplier_country   CHAR(2)      NOT NULL,
    supplier_type      VARCHAR(32)  NOT NULL,
    supplier_id        VARCHAR(64)  NOT NULL,
    product_code       VARCHAR(64)  NOT NULL,
    service_date       DATE         NOT NULL,
    quantity           INT          NOT NULL CHECK (quantity > 0),
    unit_cost_minor    BIGINT       NOT NULL,
    unit_sell_minor    BIGINT       NOT NULL,
    currency           CHAR(3)      NOT NULL,
    free_cancel_wd     INT          NOT NULL,
    penalty_pct        INT          NOT NULL,
    status             VARCHAR(16)  NOT NULL,
    hold_reference     VARCHAR(64),
    supplier_reference VARCHAR(64),
    rejection_reason   VARCHAR(255),
    UNIQUE (booking_id, position),
    CONSTRAINT line_status_valid CHECK (status IN ('PENDING', 'HOLD_REQUESTED', 'HELD', 'CONFIRMED', 'REJECTED', 'RELEASED'))
);

-- ------------------------------------------------------------------ Saga (technical process state)
CREATE TABLE saga_instance (
    saga_id          UUID         PRIMARY KEY,
    booking_id       UUID         NOT NULL UNIQUE REFERENCES booking (id),
    status           VARCHAR(24)  NOT NULL,
    attempt          INT          NOT NULL DEFAULT 0,   -- consecutive attempts without progress (drives backoff)
    next_attempt_at  TIMESTAMPTZ  NOT NULL,             -- also the lease: nobody else runs it before this time
    deadline_at      TIMESTAMPTZ  NOT NULL,             -- must finish (or compensate) before supplier holds expire
    last_error       TEXT,
    version          BIGINT       NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT saga_status_valid CHECK (status IN
        ('STARTED', 'RESERVING', 'CONFIRMING', 'COMPLETED', 'COMPENSATING', 'COMPENSATED', 'NEEDS_ATTENTION'))
);

-- The recovery worker only scans sagas that can still make progress: a partial index keeps that scan
-- proportional to in-flight work, not to the millions of completed sagas.
CREATE INDEX saga_due_idx ON saga_instance (next_attempt_at)
    WHERE status IN ('STARTED', 'RESERVING', 'CONFIRMING');
