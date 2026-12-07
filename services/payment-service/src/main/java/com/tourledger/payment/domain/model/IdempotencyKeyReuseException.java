package com.tourledger.payment.domain.model;

/**
 * The idempotency key was already used for a DIFFERENT request (other amount, booking or token). Answering with the
 * stored result would hide a bug in the caller; charging again would break the key's promise. So: reject, loudly.
 */
public class IdempotencyKeyReuseException extends PaymentRuleViolation {

    public IdempotencyKeyReuseException(String key) {
        super("idempotency key '" + key + "' was already used for a different request");
    }
}
