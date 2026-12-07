package com.tourledger.messaging.deadletter;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.support.KafkaHeaders;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Called from a consumer's {@code @DltHandler}: stores the dead letter so an operator can inspect, fix and replay it.
 * Consumers read Kafka values as raw bytes and decode them themselves, so even a message that cannot be decoded
 * is stored (and replayed) byte for byte.
 */
public class DeadLetterRecorder {

    /** Set on replayed messages; if one fails again, its new dead letter points to the one it was replayed from. */
    public static final String REPLAY_OF_HEADER = "tourledger-replay-of";

    private static final Logger log = LoggerFactory.getLogger(DeadLetterRecorder.class);

    private final DeadLetterStore store;
    private final Clock clock;

    public DeadLetterRecorder(DeadLetterStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    /**
     * @param sourceTopic the main topic this consumer reads (the replay target)
     * @param consumer    logical consumer name, e.g. notification-service
     */
    public void record(ConsumerRecord<String, byte[]> dltRecord, String sourceTopic, String consumer) {
        Map<String, byte[]> business = new LinkedHashMap<>();
        for (Header h : dltRecord.headers()) {
            if (!isBookkeeping(h.key())) {
                business.put(h.key(), h.value());
            }
        }
        String replayOf = text(dltRecord, REPLAY_OF_HEADER);
        DeadLetter letter = new DeadLetter(UUID.randomUUID(), consumer, sourceTopic, dltRecord.topic(),
                dltRecord.partition(), dltRecord.offset(), dltRecord.key(), dltRecord.value(), business,
                firstNonNull(text(dltRecord, "id"), text(dltRecord, "eventId")),
                text(dltRecord, "eventType"),
                // the cause is the real error; the outer exception is Spring's ListenerExecutionFailedException.
                // Non-blocking retry topics write kafka_exception-*, a plain DeadLetterPublishingRecoverer (blocking
                // retries) writes kafka_dlt-exception-*: accept both.
                firstNonNull(text(dltRecord, KafkaHeaders.EXCEPTION_CAUSE_FQCN),
                        text(dltRecord, KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN),
                        text(dltRecord, KafkaHeaders.EXCEPTION_FQCN),
                        text(dltRecord, KafkaHeaders.DLT_EXCEPTION_FQCN)),
                firstNonNull(text(dltRecord, KafkaHeaders.EXCEPTION_MESSAGE),
                        text(dltRecord, KafkaHeaders.DLT_EXCEPTION_MESSAGE)),
                DeadLetterStatus.PARKED, clock.instant(), null, 0,
                replayOf == null ? null : UUID.fromString(replayOf), null);
        if (store.save(letter)) {
            log.error("DEAD LETTER [{}] {} key={} eventType={} error={}: {}", consumer, sourceTopic, letter.messageKey(),
                    letter.eventType(), letter.errorClass(), letter.errorMessage());
        }
    }

    /** Spring's retry/DLT bookkeeping headers must not travel with a replay (it would start "mid-retry"). */
    static boolean isBookkeeping(String header) {
        return header.startsWith("kafka_") || header.startsWith("retry_topic-");
    }

    private static String text(ConsumerRecord<?, ?> record, String header) {
        Header h = record.headers().lastHeader(header);
        return h == null || h.value() == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    private static String firstNonNull(String... candidates) {
        for (String c : candidates) {
            if (c != null) {
                return c;
            }
        }
        return null;
    }
}
