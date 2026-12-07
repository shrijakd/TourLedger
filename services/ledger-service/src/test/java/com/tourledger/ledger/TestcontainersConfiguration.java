package com.tourledger.ledger;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Real Postgres + real Kafka (the GraalVM native image: same broker, a fraction of the memory). Schema Registry is
 * replaced by the serializer's in-memory {@code mock://} registry, shared by test producer and service in one JVM.
 */
@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

    static final String REGISTRY = "mock://ledger-it";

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
    NewTopic bookingEvents() {
        return new NewTopic("tourledger.booking.events", 1, (short) 1);
    }

    @Bean
    NewTopic paymentEvents() {
        return new NewTopic("tourledger.payment.events", 1, (short) 1);
    }
}
