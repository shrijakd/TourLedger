package com.tourledger.booking.domain.model;

/** A business invariant was about to be broken. Maps to HTTP 409/422 at the web adapter, never to 500. */
public class DomainRuleViolation extends RuntimeException {

    public DomainRuleViolation(String message) {
        super(message);
    }
}
