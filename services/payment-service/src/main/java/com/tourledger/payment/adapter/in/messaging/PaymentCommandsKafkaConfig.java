package com.tourledger.payment.adapter.in.messaging;

import com.tourledger.payment.application.service.NotFoundException;
import com.tourledger.payment.domain.model.PaymentRuleViolation;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

import java.time.Duration;

/**
 * <b>Blocking</b> retries, like booking's reply listener (ADR-0014): commands of one booking must be applied in
 * order (a RefundPayment must never overtake its ChargeCustomer), so a failing command holds its partition while
 * it is retried (0.5 s doubling to 5 s, ~30 s in total), then goes to
 * {@code tourledger.payment.commands.payment-service.dlt} and the dead_letter table.
 *
 * <p>Not retried: poison messages, idempotency-key reuse and other rule violations, refunds of unknown payments.
 * Retrying cannot fix them, and an operator must look at them anyway.
 */
@Configuration
class PaymentCommandsKafkaConfig {

    static final String DLT_SUFFIX = ".payment-service.dlt";

    @Bean
    DefaultErrorHandler kafkaErrorHandler(@Qualifier("deadLetterReplayTemplate") KafkaTemplate<String, byte[]> template,
                                          @Value("${tourledger.kafka.blocking-retry-max-elapsed:30s}") Duration maxElapsed) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
                (record, e) -> new TopicPartition(record.topic().endsWith(DLT_SUFFIX)
                        ? record.topic() : record.topic() + DLT_SUFFIX, -1));
        ExponentialBackOff backOff = new ExponentialBackOff(500, 2.0);
        backOff.setMaxInterval(5_000);
        backOff.setMaxElapsedTime(maxElapsed.toMillis());
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);
        handler.addNotRetryableExceptions(PoisonMessageException.class, PaymentRuleViolation.class,
                NotFoundException.class);
        return handler;
    }

    @Bean
    NewTopic paymentCommandsDeadLetterTopic(@Value("${tourledger.topics.payment-commands}") String source,
                                            @Value("${tourledger.kafka.partitions:12}") int partitions,
                                            @Value("${tourledger.kafka.replication-factor:3}") int replicas) {
        return TopicBuilder.name(source + DLT_SUFFIX).partitions(partitions).replicas(replicas).build();
    }
}
