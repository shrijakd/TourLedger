package com.tourledger.booking.application.service;

/** The same Idempotency-Key was sent with a different request body: a client bug, mapped to HTTP 422. */
public class IdempotencyKeyReuseException extends RuntimeException {

    public IdempotencyKeyReuseException(String key) {
        super("Idempotency-Key " + key + " was already used for a different booking request");
    }
}
