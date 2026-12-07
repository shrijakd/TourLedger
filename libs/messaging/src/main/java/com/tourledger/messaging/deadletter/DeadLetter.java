package com.tourledger.messaging.deadletter;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * A message a consumer gave up on, stored with everything needed to understand it and to replay it byte for byte.
 *
 * @param headers   business headers (eventType, traceparent...); Spring's retry/DLT bookkeeping headers are dropped
 * @param replayOf  set when this message failed again after a replay of an earlier dead letter
 */
public record DeadLetter(UUID id, String consumer, String sourceTopic, String dltTopic, int dltPartition,
                         long dltOffset, String messageKey, byte[] payload, Map<String, byte[]> headers,
                         String eventId, String eventType, String errorClass, String errorMessage,
                         DeadLetterStatus status, Instant failedAt, Instant replayedAt, int replayCount,
                         UUID replayOf, String note) {
}
