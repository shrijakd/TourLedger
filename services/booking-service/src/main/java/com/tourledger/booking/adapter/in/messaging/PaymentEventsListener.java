package com.tourledger.booking.adapter.in.messaging;

import com.tourledger.booking.application.port.in.HandlePaymentReplyUseCase;
import com.tourledger.booking.application.service.PaymentReplyService;
import com.tourledger.messaging.deadletter.DeadLetterRecorder;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Saga replies from {@code tourledger.payment.events}. Unlike notification-service, this consumer uses
 * <b>blocking</b> retries (see {@link PaymentEventsKafkaConfig}): replies about one booking must be applied in order
 * (a PaymentRefunded must never overtake its PaymentCaptured), and non-blocking retry topics would reorder them.
 */
@Component
class PaymentEventsListener {

    private static final Logger log = LoggerFactory.getLogger(PaymentEventsListener.class);

    private final PaymentEventDecoder decoder;
    private final HandlePaymentReplyUseCase replies;
    private final DeadLetterRecorder deadLetters;
    private final String sourceTopic;

    PaymentEventsListener(PaymentEventDecoder decoder, HandlePaymentReplyUseCase replies,
                          DeadLetterRecorder deadLetters,
                          @Value("${tourledger.topics.payment-events}") String sourceTopic) {
        this.decoder = decoder;
        this.replies = replies;
        this.deadLetters = deadLetters;
        this.sourceTopic = sourceTopic;
    }

    @KafkaListener(id = "payment-replies", topics = "${tourledger.topics.payment-events}",
            groupId = PaymentReplyService.CONSUMER)
    void onPaymentEvent(ConsumerRecord<String, byte[]> record) {
        decoder.decode(sourceTopic, record.value()).ifPresent(reply ->
                log.debug("{} {} for booking {}", replies.handle(reply), reply.getClass().getSimpleName(),
                        reply.bookingId()));
    }

    /** Replies that exhausted their retries (or were poison) are stored for inspection and replay. */
    @KafkaListener(id = "payment-replies-dlt", topics = "${tourledger.topics.payment-events}" + PaymentEventsKafkaConfig.DLT_SUFFIX,
            groupId = PaymentReplyService.CONSUMER + "-dlt")
    void onDeadLetter(ConsumerRecord<String, byte[]> record) {
        deadLetters.record(record, sourceTopic, PaymentReplyService.CONSUMER);
    }
}
