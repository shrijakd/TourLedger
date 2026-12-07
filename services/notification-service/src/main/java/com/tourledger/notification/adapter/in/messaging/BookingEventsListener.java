package com.tourledger.notification.adapter.in.messaging;

import com.tourledger.messaging.deadletter.DeadLetterRecorder;
import com.tourledger.notification.application.port.in.HandleBookingEventUseCase;
import com.tourledger.notification.application.port.in.HandleBookingEventUseCase.Outcome;
import com.tourledger.notification.application.service.NotificationService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.DltHandler;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.annotation.RetryableTopic;
import org.springframework.kafka.retrytopic.TopicSuffixingStrategy;
import org.springframework.retry.annotation.Backoff;
import org.springframework.stereotype.Component;

/**
 * Consumes {@code tourledger.booking.events} with NON-BLOCKING retries (ADR-0013):
 * <pre>
 * tourledger.booking.events
 *   └─ fail ─► ….notification-service.retry-0 (1 s) ─► …retry-1 (10 s) ─► …retry-2 (60 s) ─► ….notification-service.dlt
 * </pre>
 * A failing message moves aside, so the messages behind it in the partition keep flowing. That gives up strict
 * per-booking ordering for the retried message, which is fine here: each notification is independent and the
 * consumer is idempotent. Poison messages skip the retries and go straight to the DLT.
 *
 * <p>The retry/DLT topics are per consumer service, so this consumer's problems never affect ledger or booking.
 */
@Component
class BookingEventsListener {

    private static final Logger log = LoggerFactory.getLogger(BookingEventsListener.class);

    private final BookingEventDecoder decoder;
    private final HandleBookingEventUseCase handler;
    private final DeadLetterRecorder deadLetters;
    private final String sourceTopic;

    BookingEventsListener(BookingEventDecoder decoder, HandleBookingEventUseCase handler,
                          DeadLetterRecorder deadLetters,
                          @Value("${tourledger.notification.topics.booking-events}") String sourceTopic) {
        this.decoder = decoder;
        this.handler = handler;
        this.deadLetters = deadLetters;
        this.sourceTopic = sourceTopic;
    }

    @RetryableTopic(
            attempts = "${tourledger.notification.retry.attempts:4}",
            backoff = @Backoff(
                    delayExpression = "${tourledger.notification.retry.delay-ms:1000}",
                    multiplierExpression = "${tourledger.notification.retry.multiplier:10}",
                    maxDelayExpression = "${tourledger.notification.retry.max-delay-ms:60000}"),
            retryTopicSuffix = ".notification-service.retry",
            dltTopicSuffix = ".notification-service.dlt",
            topicSuffixingStrategy = TopicSuffixingStrategy.SUFFIX_WITH_INDEX_VALUE,
            exclude = PoisonMessageException.class,
            kafkaTemplate = "kafkaTemplate",
            autoCreateTopics = "true",
            numPartitions = "${tourledger.kafka.partitions:12}",
            replicationFactor = "${tourledger.kafka.replication-factor:3}")
    @KafkaListener(topics = "${tourledger.notification.topics.booking-events}", groupId = NotificationService.CONSUMER)
    void onBookingEvent(ConsumerRecord<String, byte[]> record) {
        decoder.decode(sourceTopic, record.value()).ifPresentOrElse(notice -> {
            Outcome outcome = handler.handle(notice);
            log.debug("{} {} for booking {} (event {})", outcome, notice.type(), notice.bookingId(), notice.eventId());
        }, () -> log.debug("ignoring event type not relevant to notifications at {}-{}@{}",
                record.topic(), record.partition(), record.offset()));
    }

    @DltHandler
    void onDeadLetter(ConsumerRecord<String, byte[]> record) {
        deadLetters.record(record, sourceTopic, NotificationService.CONSUMER);
    }
}
