package com.tourledger.payment;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/** Real Postgres and Kafka; Schema Registry replaced by the serializer's in-memory {@code mock://} registry. */
@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

    static final String REGISTRY = "mock://payment-it";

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

    @Bean
    NewTopic paymentCommands() {
        return new NewTopic("tourledger.payment.commands", 1, (short) 1);
    }
}
