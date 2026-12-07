package com.tourledger.ledger.domain.model;

/** An entry that would break double entry. Never retryable. */
public class LedgerRuleViolation extends RuntimeException {

    public LedgerRuleViolation(String message) {
        super(message);
    }
}
