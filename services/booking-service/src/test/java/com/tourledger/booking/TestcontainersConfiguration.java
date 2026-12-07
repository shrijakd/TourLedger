package com.tourledger.booking;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Real Postgres (same major version as compose: SKIP LOCKED, partial indexes and CHECKs behave as in production) and
 * real Kafka for the payment replies. Schema Registry is the serializer's in-memory {@code mock://} registry.
 */
@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

    static final String REGISTRY = "mock://booking-it";

    @Bean
    @ServiceConnection
    PostgreSQLContainer<?> postgres() {
        return new PostgreSQLContainer<>(DockerImageName.parse("postgres:17.12-alpine"));
    }

    @Bean
    @ServiceConnection
    KafkaContainer kafka() {
        return new KafkaContainer(DockerImageName.parse("apache/kafka-native:4.3.2"));
    }

    /** In compose the topic comes from infra/kafka/create-topics.sh; here we create it like the script would. */
    @Bean
    NewTopic paymentEvents() {
        return new NewTopic(FakePaymentService.EVENTS, 1, (short) 1);
    }

    @Bean(destroyMethod = "close")
    FakePaymentService fakePaymentService(JdbcClient jdbc, KafkaContainer kafka) {
        return new FakePaymentService(jdbc, kafka.getBootstrapServers(), REGISTRY);
    }
}
