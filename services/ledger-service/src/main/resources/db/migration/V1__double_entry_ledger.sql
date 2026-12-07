-- ledger-service schema (ADR-0015). Double entry: every journal entry has >= 2 postings, and the postings of an
-- entry sum to zero per currency. Postings are SIGNED minor units: debit = positive, credit = negative.
-- The rules are enforced HERE, by the database, so no code path (a bug, a hotfix script, a future service) can
-- write a ledger that does not balance or quietly rewrite history.

CREATE TABLE account (
    code VARCHAR(8)  PRIMARY KEY,
    name VARCHAR(64) NOT NULL,
    type VARCHAR(16) NOT NULL,
    CONSTRAINT account_type_valid CHECK (type IN ('ASSET', 'LIABILITY', 'INCOME', 'EXPENSE'))
);

INSERT INTO account (code, name, type) VALUES
    ('1000', 'Cash (PSP clearing)',      'ASSET'),
    ('2000', 'Supplier payables',        'LIABILITY'),
    ('2100', 'Customer deposits',        'LIABILITY'),
    ('4000', 'Revenue',                  'INCOME'),
    ('5000', 'Cost of sales',            'EXPENSE');

CREATE TABLE journal_entry (
    id                 UUID         PRIMARY KEY,
    source_key         VARCHAR(200) NOT NULL UNIQUE,   -- business key, e.g. PaymentCaptured:<paymentId>: idempotency
    entry_type         VARCHAR(32)  NOT NULL,
    source_event_id    UUID,                           -- Kafka eventId that caused it (trace), null for payouts
    booking_id         UUID,
    external_reference VARCHAR(64),                    -- PSP reference: the reconciliation key
    business_date      DATE         NOT NULL,          -- UTC date the money moved / the fact happened
    description        VARCHAR(255) NOT NULL,
    recorded_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT journal_entry_type_valid
        CHECK (entry_type IN ('PAYMENT_CAPTURED', 'PAYMENT_REFUNDED', 'BOOKING_CONFIRMED', 'SUPPLIER_PAYOUT'))
);
CREATE INDEX journal_entry_booking_idx ON journal_entry (booking_id);
CREATE INDEX journal_entry_date_idx ON journal_entry (business_date, entry_type);

CREATE TABLE posting (
    id               BIGINT       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    journal_entry_id UUID         NOT NULL REFERENCES journal_entry (id),
    account_code     VARCHAR(8)   NOT NULL REFERENCES account (code),
    amount_minor     BIGINT       NOT NULL,
    currency         CHAR(3)      NOT NULL,
    supplier_id      VARCHAR(64),                      -- sub-ledger: who a payable is owed to
    CONSTRAINT posting_not_zero CHECK (amount_minor <> 0),
    CONSTRAINT posting_payable_names_supplier CHECK (account_code <> '2000' OR supplier_id IS NOT NULL)
);
CREATE INDEX posting_entry_idx ON posting (journal_entry_id);
CREATE INDEX posting_account_idx ON posting (account_code, currency);

-- Balance check. DEFERRED: it runs at COMMIT, after all postings of the entry are in, so the application can insert
-- an entry and its postings in any order within one transaction.
CREATE FUNCTION ledger_assert_balanced(entry UUID) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    postings   INT;
    unbalanced TEXT;
BEGIN
    SELECT count(*) INTO postings FROM posting WHERE journal_entry_id = entry;
    IF postings < 2 THEN
        RAISE EXCEPTION 'journal entry % has % posting(s), double entry needs at least 2', entry, postings
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT string_agg(currency || ' ' || total, ', ') INTO unbalanced
      FROM (SELECT currency, sum(amount_minor) AS total FROM posting WHERE journal_entry_id = entry
             GROUP BY currency HAVING sum(amount_minor) <> 0) t;
    IF unbalanced IS NOT NULL THEN
        RAISE EXCEPTION 'journal entry % does not balance: %', entry, unbalanced USING ERRCODE = 'check_violation';
    END IF;
END
$$;

CREATE FUNCTION ledger_entry_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM ledger_assert_balanced(NEW.id);
    RETURN NULL;
END
$$;

CREATE FUNCTION ledger_posting_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM ledger_assert_balanced(NEW.journal_entry_id);   -- also stops postings added to an OLD entry
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER journal_entry_balanced AFTER INSERT ON journal_entry
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_entry_balanced();
CREATE CONSTRAINT TRIGGER posting_balanced AFTER INSERT ON posting
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_posting_balanced();

-- Append-only: a booked entry is never changed or removed. Mistakes are corrected with a reversing entry, so the
-- history of what we believed, and when, survives (auditors ask exactly that).
CREATE FUNCTION ledger_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only: post a reversing entry instead of %', TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'restrict_violation';
END
$$;

CREATE TRIGGER journal_entry_append_only BEFORE UPDATE OR DELETE ON journal_entry
    FOR EACH ROW EXECUTE FUNCTION ledger_append_only();
CREATE TRIGGER journal_entry_no_truncate BEFORE TRUNCATE ON journal_entry
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_append_only();
CREATE TRIGGER posting_append_only BEFORE UPDATE OR DELETE ON posting
    FOR EACH ROW EXECUTE FUNCTION ledger_append_only();
CREATE TRIGGER posting_no_truncate BEFORE TRUNCATE ON posting
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_append_only();

-- Suppliers seen in confirmed bookings, with the country whose working days govern their payouts.
CREATE TABLE supplier (
    id         VARCHAR(64) PRIMARY KEY,
    country    CHAR(2),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE payout (
    id               UUID        PRIMARY KEY,
    supplier_id      VARCHAR(64) NOT NULL REFERENCES supplier (id),
    amount_minor     BIGINT      NOT NULL,
    currency         CHAR(3)     NOT NULL,
    value_date       DATE        NOT NULL,             -- a working day in the supplier's calendar
    run_date         DATE        NOT NULL,
    journal_entry_id UUID        NOT NULL REFERENCES journal_entry (id),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT payout_amount_positive CHECK (amount_minor > 0)
);
CREATE INDEX payout_supplier_idx ON payout (supplier_id, created_at);

-- What we owe each supplier per booking (the detail behind account 2000), and which payout settled it.
CREATE TABLE supplier_obligation (
    booking_id       UUID        NOT NULL,
    supplier_id      VARCHAR(64) NOT NULL REFERENCES supplier (id),
    currency         CHAR(3)     NOT NULL,
    amount_minor     BIGINT      NOT NULL,
    journal_entry_id UUID        NOT NULL REFERENCES journal_entry (id),
    payout_id        UUID        REFERENCES payout (id),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (booking_id, supplier_id, currency),
    CONSTRAINT obligation_amount_positive CHECK (amount_minor > 0)
);
CREATE INDEX supplier_obligation_unpaid_idx ON supplier_obligation (supplier_id) WHERE payout_id IS NULL;

CREATE TABLE reconciliation_run (
    id                UUID        PRIMARY KEY,
    business_date     DATE        NOT NULL,
    status            VARCHAR(32) NOT NULL,
    discrepancy_count INT         NOT NULL,
    ledger_movements  INT         NOT NULL,
    psp_movements     INT         NOT NULL,
    trial_balance     JSONB       NOT NULL,            -- {"EUR": 0, ...}: every currency must be zero
    completed_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT reconciliation_status_valid CHECK (status IN ('BALANCED', 'DISCREPANCIES_FOUND'))
);
CREATE INDEX reconciliation_run_date_idx ON reconciliation_run (business_date, completed_at DESC);

CREATE TABLE reconciliation_discrepancy (
    id                  BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id              UUID        NOT NULL REFERENCES reconciliation_run (id),
    type                VARCHAR(32) NOT NULL,
    reference           VARCHAR(64),
    currency            CHAR(3),
    ledger_amount_minor BIGINT,
    psp_amount_minor    BIGINT,
    CONSTRAINT discrepancy_type_valid CHECK (type IN ('MISSING_IN_LEDGER', 'MISSING_IN_PAYMENTS', 'AMOUNT_MISMATCH',
                                                     'TRIAL_BALANCE_NOT_ZERO'))
);
CREATE INDEX reconciliation_discrepancy_run_idx ON reconciliation_discrepancy (run_id);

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

-- Transactional outbox (ADR-0002): SupplierPayoutCompleted, ReconciliationCompleted.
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

CREATE PUBLICATION ledger_outbox_pub FOR TABLE outbox;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'debezium') THEN
        GRANT SELECT ON outbox TO debezium;
    END IF;
END
$$;
