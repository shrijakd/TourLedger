-- Allotment per product per day.
CREATE TABLE inventory (
    supplier_id   VARCHAR(64)  NOT NULL,
    product_code  VARCHAR(64)  NOT NULL,
    service_date  DATE         NOT NULL,
    supplier_type VARCHAR(32)  NOT NULL,
    capacity      INT          NOT NULL,
    held          INT          NOT NULL DEFAULT 0,
    confirmed     INT          NOT NULL DEFAULT 0,
    version       BIGINT       NOT NULL DEFAULT 0,   -- optimistic locking
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (supplier_id, product_code, service_date),
    CONSTRAINT inventory_non_negative CHECK (capacity >= 0 AND held >= 0 AND confirmed >= 0),
    -- Last line of defence against overbooking: even buggy application code cannot oversell.
    CONSTRAINT inventory_no_overbooking CHECK (held + confirmed <= capacity)
);

-- Holds are keyed by the CALLER's idempotency key: PUT /holds/{hold_key} is naturally idempotent.
CREATE TABLE hold (
    hold_key          VARCHAR(160) PRIMARY KEY,
    hold_id           UUID         NOT NULL UNIQUE,
    request_hash      CHAR(64),                       -- NULL for release tombstones
    supplier_id       VARCHAR(64),
    product_code      VARCHAR(64),
    service_date      DATE,
    supplier_type     VARCHAR(32),
    quantity          INT          NOT NULL DEFAULT 0,
    status            VARCHAR(16)  NOT NULL,
    rejection_reason  VARCHAR(64),
    confirmation_ref  VARCHAR(64),
    expires_at        TIMESTAMPTZ,
    version           BIGINT       NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT hold_status_valid CHECK (status IN ('HELD', 'CONFIRMED', 'RELEASED', 'EXPIRED', 'REJECTED'))
    -- No FK to inventory on purpose: a REJECTED hold may reference a product that does not exist
    -- (PRODUCT_NOT_AVAILABLE), and tombstones reference nothing.
);

-- The expiry sweeper only ever looks at HELD holds: a partial index keeps that scan tiny.
CREATE INDEX hold_expiry_idx ON hold (expires_at) WHERE status = 'HELD';
