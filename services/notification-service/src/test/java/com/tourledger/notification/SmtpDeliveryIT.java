package com.tourledger.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tourledger.events.booking.BookingCancelled;
import com.tourledger.events.common.EventMetadata;
import com.tourledger.events.common.Money;
import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.subject.TopicRecordNameStrategy;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Real SMTP: the service sends through Mailpit (Testcontainers), and the test reads the mailbox through Mailpit's API.
 * Proves the whole path: BookingCancelled on Kafka → notification row → dispatcher → SMTP → inbox.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "tourledger.kafka.partitions=1",
        "tourledger.kafka.replication-factor=1",
        "tourledger.notification.schema-registry-url=mock://notification-smtp-it",
        "tourledger.notification.dispatch-interval=200ms",
        "tourledger.notification.email.transport=smtp"
})
@Import(TestcontainersConfiguration.class)
class SmtpDeliveryIT {

    private static final String TOPIC = "tourledger.booking.events";

    @Container
    static final GenericContainer<?> mailpit = new GenericContainer<>("axllent/mailpit:v1.29")
            .withExposedPorts(1025, 8025)
            .waitingFor(Wait.forHttp("/readyz").forPort(8025));

    @DynamicPropertySource
    static void smtp(DynamicPropertyRegistry registry) {
        registry.add("spring.mail.host", mailpit::getHost);
        registry.add("spring.mail.port", () -> mailpit.getMappedPort(1025));
    }

    @Autowired
    @Qualifier("kafkaTemplate")
    private KafkaTemplate<String, byte[]> kafka;

    @Autowired
    private TestRestTemplate rest;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private final KafkaAvroSerializer avro = new KafkaAvroSerializer();

    {
        avro.configure(Map.of(AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, "mock://notification-smtp-it",
                AbstractKafkaSchemaSerDeConfig.VALUE_SUBJECT_NAME_STRATEGY, TopicRecordNameStrategy.class.getName()),
                false);
    }

    @Test
    void cancellationReachesTheCustomersInboxOnceWithTheNotificationIdAsMessageId() throws Exception {
        UUID bookingId = UUID.randomUUID();
        byte[] event = avro.serialize(TOPIC, cancelled(bookingId));
        kafka.send(new ProducerRecord<>(TOPIC, bookingId.toString(), event)).join();
        kafka.send(new ProducerRecord<>(TOPIC, bookingId.toString(), event)).join();   // redelivery

        String ref = bookingId.toString().substring(0, 8).toUpperCase();
        JsonNode message = await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(250))
                .until(() -> messagesAbout(ref), list -> !list.isEmpty()).getFirst();

        assertThat(message.at("/To/0/Address").asText()).isEqualTo("bookings@agency42.example");
        assertThat(message.at("/From/Address").asText()).isEqualTo("no-reply@tourledger.example");
        assertThat(message.get("Subject").asText()).isEqualTo("Your booking " + ref + " was cancelled");
        assertThat(message.get("Snippet").asText())
                .contains("Refund: EUR 2900.00 (supplier cancellation fees of EUR 1000.00 apply)");

        JsonNode notification = rest.getForObject("/api/v1/notifications?bookingId=" + bookingId, JsonNode.class).get(0);
        assertThat(message.get("MessageID").asText()).isEqualTo(notification.get("id").asText() + "@tourledger");

        Thread.sleep(1500);   // the duplicate event must not produce a second e-mail
        assertThat(messagesAbout(ref)).hasSize(1);
    }

    private List<JsonNode> messagesAbout(String ref) throws Exception {
        URI uri = URI.create("http://" + mailpit.getHost() + ":" + mailpit.getMappedPort(8025) + "/api/v1/messages");
        JsonNode body = json.readTree(http.send(HttpRequest.newBuilder(uri).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body());
        return StreamSupport.stream(body.get("messages").spliterator(), false)
                .filter(m -> m.get("Subject").asText().contains(ref)).toList();
    }

    private static BookingCancelled cancelled(UUID bookingId) {
        return BookingCancelled.newBuilder()
                .setMetadata(EventMetadata.newBuilder().setEventId(UUID.randomUUID()).setEventType("BookingCancelled")
                        .setOccurredAt(Instant.now()).setProducer("booking-service")
                        .setCorrelationId(UUID.randomUUID().toString()).build())
                .setBookingId(bookingId)
                .setCustomerId("agency-42")
                .setReason("change of plans")
                .setSupplierPenalty(Money.newBuilder().setAmountMinor(100_000).setCurrency("EUR").build())
                .setCustomerRefund(Money.newBuilder().setAmountMinor(290_000).setCurrency("EUR").build())
                .setCancellationDate(LocalDate.now())
                .build();
    }
}
