package com.tourledger.booking.adapter.in.messaging;

/**
 * The message can never be processed as it is (undecodable bytes, unknown schema id). NOT retryable: it goes
 * straight to the dead-letter topic.
 */
class PoisonMessageException extends RuntimeException {

    PoisonMessageException(String message, Throwable cause) {
        super(message, cause);
    }
}
