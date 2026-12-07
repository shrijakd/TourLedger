-- Phase 5: customer cancellations (ADR-0018).

-- 1. New entry type. Revenue for the refunded part and the released supplier costs are reversed by a NEW entry:
--    the journal stays append-only.
ALTER TABLE journal_entry DROP CONSTRAINT journal_entry_type_valid;
ALTER TABLE journal_entry ADD CONSTRAINT journal_entry_type_valid CHECK (entry_type IN
    ('PAYMENT_CAPTURED', 'PAYMENT_REFUNDED', 'BOOKING_CONFIRMED', 'BOOKING_CANCELLED', 'SUPPLIER_PAYOUT'));

-- 2. Obligations become signed: a cancellation adds a NEGATIVE row next to the original (history kept, nothing
--    updated). Payouts pay the net per supplier and currency; a negative net (the supplier owes us) is carried over.
ALTER TABLE supplier_obligation ADD COLUMN kind VARCHAR(16) NOT NULL DEFAULT 'BOOKING';
ALTER TABLE supplier_obligation DROP CONSTRAINT supplier_obligation_pkey;
ALTER TABLE supplier_obligation ADD PRIMARY KEY (booking_id, supplier_id, currency, kind);
ALTER TABLE supplier_obligation DROP CONSTRAINT obligation_amount_positive;
ALTER TABLE supplier_obligation ADD CONSTRAINT obligation_kind_valid CHECK (kind IN ('BOOKING', 'CANCELLATION'));
ALTER TABLE supplier_obligation ADD CONSTRAINT obligation_amount_signed CHECK (
    (kind = 'BOOKING' AND amount_minor > 0) OR (kind = 'CANCELLATION' AND amount_minor < 0));
