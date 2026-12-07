package com.tourledger.booking.adapter.in.messaging;

import com.tourledger.booking.application.service.NotFoundException;
import com.tourledger.booking.domain.model.DomainRuleViolation;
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
 * <b>Blocking</b> retries for the saga reply listener (ADR-0013 point 2 exception, ADR-0014):
 * a failing reply is retried in place (0.5 s, 1 s, 2 s, 4 s, then 5 s until ~30 s have passed) while later replies
 * of the same partition wait. Order matters more than throughput here: replies of one booking must be applied in
 * the order payment-service produced them.
 *
 * <p>Then the record goes to {@code tourledger.payment.events.booking-service.dlt} and into the dead_letter table.
 * Poison messages, unknown bookings and replies the booking refuses (domain rule violations) skip the retries:
 * retrying cannot fix them. Optimistic-lock conflicts with a running saga ARE retried (they resolve themselves).
 */
@Configuration
class PaymentEventsKafkaConfig {

    static final String DLT_SUFFIX = ".booking-service.dlt";

    @Bean
    DefaultErrorHandler kafkaErrorHandler(@Qualifier("deadLetterReplayTemplate") KafkaTemplate<String, byte[]> template,
                                          @Value("${tourledger.kafka.blocking-retry-max-elapsed:30s}") Duration maxElapsed) {
        // partition -1: let the producer choose by key, so the DLT may have fewer partitions than the source
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
                (record, e) -> new TopicPartition(record.topic().endsWith(DLT_SUFFIX)
                        ? record.topic() : record.topic() + DLT_SUFFIX, -1));
        ExponentialBackOff backOff = new ExponentialBackOff(500, 2.0);
        backOff.setMaxInterval(5_000);
        backOff.setMaxElapsedTime(maxElapsed.toMillis());
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);
        handler.addNotRetryableExceptions(PoisonMessageException.class, DomainRuleViolation.class,
                NotFoundException.class);
        return handler;
    }

    @Bean
    NewTopic paymentEventsDeadLetterTopic(@Value("${tourledger.topics.payment-events}") String source,
                                          @Value("${tourledger.kafka.partitions:12}") int partitions,
                                          @Value("${tourledger.kafka.replication-factor:3}") int replicas) {
        return TopicBuilder.name(source + DLT_SUFFIX).partitions(partitions).replicas(replicas).build();
    }
}
