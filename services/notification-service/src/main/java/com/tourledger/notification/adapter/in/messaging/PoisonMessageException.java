package com.tourledger.notification.adapter.in.messaging;

/**
 * The message can never be processed as it is (undecodable bytes, unknown schema id). NOT retryable: retrying a
 * poison message only delays the messages behind it. It goes straight to the dead-letter topic.
 */
class PoisonMessageException extends RuntimeException {

    PoisonMessageException(String message, Throwable cause) {
        super(message, cause);
    }
}
