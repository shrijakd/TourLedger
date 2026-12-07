package com.tourledger.payment.adapter.in.messaging;

/** Undecodable bytes or an unknown schema id: never retryable, straight to the dead-letter topic. */
class PoisonMessageException extends RuntimeException {

    PoisonMessageException(String message, Throwable cause) {
        super(message, cause);
    }
}
