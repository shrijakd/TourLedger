package com.tourledger.messaging.outbox;

import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.JdbcClientAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Clock;

/** Producer side: services that set {@code tourledger.outbox.enabled=true} get an {@link OutboxWriter}. */
@AutoConfiguration(after = JdbcClientAutoConfiguration.class)
@ConditionalOnClass(KafkaAvroSerializer.class)
@ConditionalOnProperty(prefix = "tourledger.outbox", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(OutboxProperties.class)
public class OutboxAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    AvroPayloadSerializer avroPayloadSerializer(OutboxProperties props) {
        return new AvroPayloadSerializer(props);
    }

    @Bean
    @ConditionalOnMissingBean
    TraceContextCapture outboxTraceContextCapture(ObjectProvider<Tracer> tracer, ObjectProvider<Propagator> propagator) {
        return new MicrometerTraceContextCapture(tracer, propagator);
    }

    @Bean
    @ConditionalOnMissingBean
    OutboxWriter outboxWriter(JdbcClient jdbc, AvroPayloadSerializer serializer, TraceContextCapture trace) {
        return new OutboxWriter(jdbc, serializer, trace);
    }

    @Bean
    @ConditionalOnMissingBean
    OutboxRetentionJob outboxRetentionJob(JdbcClient jdbc, OutboxProperties props, ObjectProvider<Clock> clock) {
        return new OutboxRetentionJob(jdbc, props, clock.getIfAvailable(Clock::systemUTC));
    }
}
