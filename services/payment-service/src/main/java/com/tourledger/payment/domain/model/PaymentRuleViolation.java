package com.tourledger.payment.domain.model;

/** A command or transition the payment rules forbid. Never retryable: the same input fails the same way. */
public class PaymentRuleViolation extends RuntimeException {

    public PaymentRuleViolation(String message) {
        super(message);
    }
}
