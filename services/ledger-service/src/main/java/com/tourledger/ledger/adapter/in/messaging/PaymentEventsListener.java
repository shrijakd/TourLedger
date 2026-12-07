package com.tourledger.ledger.adapter.in.messaging;

import com.tourledger.ledger.application.port.in.RecordLedgerEventUseCase;
import com.tourledger.ledger.domain.model.LedgerRuleViolation;
import com.tourledger.messaging.deadletter.DeadLetterRecorder;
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

/** {@code tourledger.payment.events} → journal entries. Retries: 1 s, 10 s, 60 s, then DLT (ADR-0013). */
@Component
class PaymentEventsListener {

    private static final Logger log = LoggerFactory.getLogger(PaymentEventsListener.class);

    private final LedgerEventDecoder decoder;
    private final RecordLedgerEventUseCase ledger;
    private final DeadLetterRecorder deadLetters;
    private final String sourceTopic;

    PaymentEventsListener(LedgerEventDecoder decoder, RecordLedgerEventUseCase ledger, DeadLetterRecorder deadLetters,
                        @Value("${tourledger.topics.payment-events}") String sourceTopic) {
        this.decoder = decoder;
        this.ledger = ledger;
        this.deadLetters = deadLetters;
        this.sourceTopic = sourceTopic;
    }

    @RetryableTopic(
            attempts = "${tourledger.ledger.retry.attempts:4}",
            backoff = @Backoff(
                    delayExpression = "${tourledger.ledger.retry.delay-ms:1000}",
                    multiplierExpression = "${tourledger.ledger.retry.multiplier:10}",
                    maxDelayExpression = "${tourledger.ledger.retry.max-delay-ms:60000}"),
            retryTopicSuffix = ".ledger-service.retry",
            dltTopicSuffix = ".ledger-service.dlt",
            topicSuffixingStrategy = TopicSuffixingStrategy.SUFFIX_WITH_INDEX_VALUE,
            exclude = {PoisonMessageException.class, LedgerRuleViolation.class},
            kafkaTemplate = "kafkaTemplate",
            autoCreateTopics = "true",
            numPartitions = "${tourledger.kafka.partitions:12}",
            replicationFactor = "${tourledger.kafka.replication-factor:3}")
    @KafkaListener(id = "ledger-payment-events", topics = "${tourledger.topics.payment-events}",
            groupId = LedgerConsumers.CONSUMER)
    void onPaymentEvent(ConsumerRecord<String, byte[]> record) {
        decoder.decode(sourceTopic, record.value()).ifPresent(event ->
                log.debug("{} {} for booking {}", ledger.record(event), event.getClass().getSimpleName(),
                        event.bookingId()));
    }

    @DltHandler
    void onDeadLetter(ConsumerRecord<String, byte[]> record) {
        deadLetters.record(record, sourceTopic, LedgerConsumers.CONSUMER);
    }
}
