package com.tourledger.supplier.application.service;

/** The same idempotency key was sent with a different request body. A client bug; mapped to HTTP 422. */
public class IdempotencyKeyReuseException extends RuntimeException {

    public IdempotencyKeyReuseException(String key) {
        super("idempotency key " + key + " was already used for a different request");
    }
}
