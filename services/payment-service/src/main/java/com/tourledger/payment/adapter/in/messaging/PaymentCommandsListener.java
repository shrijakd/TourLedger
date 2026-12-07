package com.tourledger.payment.adapter.in.messaging;

import com.tourledger.messaging.deadletter.DeadLetterRecorder;
import com.tourledger.payment.application.port.in.HandlePaymentCommandUseCase;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Commands from the booking saga. The listener only records the work (one short transaction); the PSP call happens
 * after commit on another thread, so PSP latency never stalls the partition or trips {@code max.poll.interval.ms}.
 */
@Component
class PaymentCommandsListener {

    static final String CONSUMER = "payment-service";

    private static final Logger log = LoggerFactory.getLogger(PaymentCommandsListener.class);

    private final PaymentCommandDecoder decoder;
    private final HandlePaymentCommandUseCase commands;
    private final DeadLetterRecorder deadLetters;
    private final String sourceTopic;

    PaymentCommandsListener(PaymentCommandDecoder decoder, HandlePaymentCommandUseCase commands,
                            DeadLetterRecorder deadLetters,
                            @Value("${tourledger.topics.payment-commands}") String sourceTopic) {
        this.decoder = decoder;
        this.commands = commands;
        this.deadLetters = deadLetters;
        this.sourceTopic = sourceTopic;
    }

    @KafkaListener(id = "payment-commands", topics = "${tourledger.topics.payment-commands}", groupId = CONSUMER)
    void onCommand(ConsumerRecord<String, byte[]> record) {
        decoder.decode(sourceTopic, record.value()).ifPresent(command ->
                log.info("{} {} key={} booking={}", commands.handle(command), command.getClass().getSimpleName(),
                        command.idempotencyKey(), command.bookingId()));
    }

    @KafkaListener(id = "payment-commands-dlt", topics = "${tourledger.topics.payment-commands}"
            + PaymentCommandsKafkaConfig.DLT_SUFFIX, groupId = CONSUMER + "-dlt")
    void onDeadLetter(ConsumerRecord<String, byte[]> record) {
        deadLetters.record(record, sourceTopic, CONSUMER);
    }
}
