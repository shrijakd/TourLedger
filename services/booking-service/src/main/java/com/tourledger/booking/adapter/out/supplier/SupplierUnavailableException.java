package com.tourledger.booking.adapter.out.supplier;

/**
 * The supplier did not give a definitive answer (5xx, 429). Retryable by Resilience4j; if retries run out the
 * gateway reports the outcome as UNKNOWN, never as a rejection.
 */
class SupplierUnavailableException extends RuntimeException {

    SupplierUnavailableException(String message) {
        super(message);
    }
}
