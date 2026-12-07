package com.tourledger.supplier.application.service;

/** Contention did not resolve within the retry budget. Mapped to 503 + Retry-After; the caller retries with the same key. */
public class ConcurrencyConflictException extends RuntimeException {

    public ConcurrencyConflictException(Throwable cause) {
        super("too much contention, retry with the same idempotency key", cause);
    }
}
