package com.tourledger.ledger.adapter.in.messaging;

/** Undecodable message: never retryable, straight to the dead-letter topic. */
class PoisonMessageException extends RuntimeException {

    PoisonMessageException(String message, Throwable cause) {
        super(message, cause);
    }
}
