package com.tourledger.messaging;

import com.tourledger.messaging.deadletter.DeadLetterController;
import com.tourledger.messaging.deadletter.DeadLetterMetrics;
import com.tourledger.messaging.deadletter.DeadLetterRecorder;
import com.tourledger.messaging.deadletter.DeadLetterReplayer;
import com.tourledger.messaging.deadletter.DeadLetterStore;
import com.tourledger.messaging.idempotency.ProcessedEvents;
import com.tourledger.messaging.idempotency.ProcessedEventsRetentionJob;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.JdbcClientAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;

/**
 * Registers the consumer plumbing in every service that has a database and Kafka. Services only have to create the
 * two tables (see {@link ProcessedEvents} and {@link DeadLetterStore}) and call the beans.
 */
@AutoConfiguration(after = {JdbcClientAutoConfiguration.class, KafkaAutoConfiguration.class})
@ConditionalOnBean({JdbcClient.class, KafkaProperties.class})
public class MessagingAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    ProcessedEvents processedEvents(JdbcClient jdbc) {
        return new ProcessedEvents(jdbc);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(name = "tourledger.messaging.processed-events.retention")
    ProcessedEventsRetentionJob processedEventsRetentionJob(ProcessedEvents processedEvents,
                                                            @Value("${tourledger.messaging.processed-events.retention}") Duration retention,
                                                            ObjectProvider<Clock> clock) {
        return new ProcessedEventsRetentionJob(processedEvents, retention, clock.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    @ConditionalOnMissingBean
    DeadLetterStore deadLetterStore(JdbcClient jdbc) {
        return new DeadLetterStore(jdbc);
    }

    @Bean
    @ConditionalOnMissingBean
    DeadLetterRecorder deadLetterRecorder(DeadLetterStore store, ObjectProvider<Clock> clock) {
        return new DeadLetterRecorder(store, clock.getIfAvailable(Clock::systemUTC));
    }

    /**
     * Its own producer (String keys, raw byte values) so replay never depends on how the service configured its
     * main KafkaTemplate. acks=all + idempotence: a replayed message is durable once replay returns.
     * Bootstrap servers come from {@link KafkaConnectionDetails}, like Boot's own factories, so Testcontainers'
     * {@code @ServiceConnection} and cloud bindings override the configured value here too. Observed, like Boot's
     * own template.
     */
    @Bean
    KafkaTemplate<String, byte[]> deadLetterReplayTemplate(KafkaProperties properties, ObjectProvider<SslBundles> ssl,
                                                           ObjectProvider<KafkaConnectionDetails> connection) {
        Map<String, Object> config = properties.buildProducerProperties(ssl.getIfAvailable());
        connection.ifAvailable(details ->
                config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, String.join(",", details.getBootstrapServers())));
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        config.remove(ProducerConfig.TRANSACTIONAL_ID_CONFIG);
        KafkaTemplate<String, byte[]> template = new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(config));
        // Like Boot's template (ADR-0019): a replay or DLT publish is a span in the failing message's trace, and the
        // metric has the same name and tags as every other template's (Prometheus refuses mixed tag sets).
        template.setObservationEnabled(true);
        return template;
    }

    @Bean
    @ConditionalOnMissingBean
    DeadLetterReplayer deadLetterReplayer(DeadLetterStore store, ObjectProvider<Clock> clock,
                                          KafkaTemplate<String, byte[]> deadLetterReplayTemplate) {
        return new DeadLetterReplayer(store, deadLetterReplayTemplate, clock.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    @ConditionalOnMissingBean
    DeadLetterMetrics deadLetterMetrics(DeadLetterStore store) {
        return new DeadLetterMetrics(store);
    }

    @Bean
    @ConditionalOnMissingBean
    DeadLetterController deadLetterController(DeadLetterStore store, DeadLetterReplayer replayer) {
        return new DeadLetterController(store, replayer);
    }
}
