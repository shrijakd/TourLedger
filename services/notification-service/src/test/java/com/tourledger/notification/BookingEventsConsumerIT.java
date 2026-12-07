package com.tourledger.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.tourledger.events.booking.BookingConfirmed;
import com.tourledger.events.common.BookingLine;
import com.tourledger.events.common.EventMetadata;
import com.tourledger.events.common.Money;
import com.tourledger.events.common.SupplierType;
import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.subject.TopicRecordNameStrategy;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.testcontainers.kafka.KafkaContainer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The consumer contract of ADR-0009 / ADR-0013 against real Kafka and Postgres:
 * duplicates have no effect, poison goes straight to the DLT, transient failures are retried, then parked, then
 * replayed after the fix.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "tourledger.kafka.partitions=1",
        "tourledger.kafka.replication-factor=1",
        "tourledger.notification.schema-registry-url=mock://notification-it",
        "tourledger.notification.retry.delay-ms=200",
        "tourledger.notification.retry.multiplier=2",
        "tourledger.notification.retry.max-delay-ms=1000",
        "tourledger.notification.dispatch-interval=200ms",
        "management.otlp.tracing.export.enabled=false"
})
@AutoConfigureObservability
@Import(TestcontainersConfiguration.class)
class BookingEventsConsumerIT {

    private static final String TOPIC = "tourledger.booking.events";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    @Qualifier("kafkaTemplate")
    private KafkaTemplate<String, byte[]> kafka;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private KafkaContainer kafkaContainer;

    private final KafkaAvroSerializer avro = new KafkaAvroSerializer();

    {
        avro.configure(Map.of(AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, "mock://notification-it",
                AbstractKafkaSchemaSerDeConfig.VALUE_SUBJECT_NAME_STRATEGY, TopicRecordNameStrategy.class.getName()),
                false);
    }

    @Test
    void probesAreUp() {
        assertThat(rest.getForObject("/actuator/health/readiness", String.class)).contains("\"UP\"");
    }

    @Test
    void aDuplicateDeliveryHasNoEffect() throws Exception {
        UUID bookingId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        byte[] event = confirmed(eventId, bookingId, "agency-42");

        send(bookingId, event);
        send(bookingId, event);   // at-least-once delivery: the same event arrives twice

        JsonNode sent = await().atMost(Duration.ofSeconds(20)).until(() -> notifications(bookingId),
                n -> n.size() >= 1 && "SENT".equals(n.get(0).get("status").asText()));
        Thread.sleep(1500);       // give the duplicate every chance to create a second notification
        JsonNode all = notifications(bookingId);

        assertThat(all).hasSize(1);
        assertThat(sent.get(0).get("type").asText()).isEqualTo("BOOKING_CONFIRMED");
        assertThat(sent.get(0).get("recipient").asText()).isEqualTo("bookings@agency42.example");
        assertThat(sent.get(0).get("subject").asText()).contains("is confirmed");
        assertThat(jdbc.sql("SELECT count(*) FROM processed_event WHERE event_id = :id").param("id", eventId)
                .query(Long.class).single()).isEqualTo(1L);

        // Phase 6 (ADR-0019): sends are observed by type and outcome, the backlog is a gauge
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(rest.getForObject("/actuator/prometheus", String.class))
                .containsPattern("tourledger_notifications_send_seconds_count\\{[^}]*outcome=\"sent\"[^}]*type=\"BOOKING_CONFIRMED\"")
                .containsPattern("tourledger_notifications\\{[^}]*status=\"FAILED\"")
                .contains("tourledger_notifications_pending_oldest_age_seconds", "tourledger_dead_letters_parked"));
    }

    @Test
    void aPoisonMessageSkipsTheRetriesAndIsParked() {
        UUID key = UUID.randomUUID();
        send(key, "this is not avro".getBytes(StandardCharsets.UTF_8));

        JsonNode letter = awaitParked(key.toString());

        assertThat(letter.get("errorClass").asText()).endsWith("PoisonMessageException");
        assertThat(letter.get("sourceTopic").asText()).isEqualTo(TOPIC);
        assertThat(letter.get("dltTopic").asText()).isEqualTo(TOPIC + ".notification-service.dlt");
        // retrying cannot fix undecodable bytes: it went straight to the DLT, never through a retry topic
        assertThat(keysIn(TOPIC + ".notification-service.retry-0")).doesNotContain(key.toString());

        // replaying it unchanged fails again: it comes back as a NEW dead letter that points to the first one
        rest.postForEntity("/api/v1/admin/dead-letters/{id}/replay", null, JsonNode.class, letter.get("id").asText());
        JsonNode again = await().atMost(Duration.ofSeconds(20)).until(() -> parked(key.toString()),
                l -> l.size() == 1 && !l.get(0).get("id").equals(letter.get("id"))).get(0);
        assertThat(again.get("replayOf").asText()).isEqualTo(letter.get("id").asText());
    }

    @Test
    void transientFailureIsRetriedThenParkedThenReplayedAfterTheFix() {
        UUID bookingId = UUID.randomUUID();
        String customer = "new-customer-" + UUID.randomUUID();   // not synced from the CRM yet
        send(bookingId, confirmed(UUID.randomUUID(), bookingId, customer));

        JsonNode letter = awaitParked(bookingId.toString());
        assertThat(letter.get("errorClass").asText()).endsWith("UnknownRecipientException");
        assertThat(letter.get("eventType").asText()).isEqualTo("BookingConfirmed");
        assertThat(notifications(bookingId)).isEmpty();          // the failed attempts left nothing behind
        for (int i = 0; i < 3; i++) {                            // retried 3 times (1 s, 10 s, 60 s in production)
            assertThat(keysIn(TOPIC + ".notification-service.retry-" + i)).contains(bookingId.toString());
        }

        // the operator fixes the data, then replays
        rest.put("/api/v1/admin/contacts/{id}", Map.of("email", "ops@new-customer.example"), customer);
        var replay = rest.postForEntity("/api/v1/admin/dead-letters/{id}/replay", null, JsonNode.class,
                letter.get("id").asText());
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody().get("status").asText()).isEqualTo("REPLAYED");

        JsonNode sent = await().atMost(Duration.ofSeconds(20)).until(() -> notifications(bookingId),
                n -> n.size() == 1 && "SENT".equals(n.get(0).get("status").asText()));
        assertThat(sent.get(0).get("recipient").asText()).isEqualTo("ops@new-customer.example");
        assertThat(parked(bookingId.toString())).isEmpty();

        // a second replay of the same letter is refused
        assertThat(rest.postForEntity("/api/v1/admin/dead-letters/{id}/replay", null, String.class,
                letter.get("id").asText()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    // ------------------------------------------------------------------ helpers

    private void send(UUID key, byte[] value) {
        ProducerRecord<String, byte[]> record = new ProducerRecord<>(TOPIC, key.toString(), value);
        record.headers().add("eventType", "BookingConfirmed".getBytes(StandardCharsets.UTF_8));
        kafka.send(record).join();
    }

    private byte[] confirmed(UUID eventId, UUID bookingId, String customerId) {
        Money price = Money.newBuilder().setAmountMinor(390_000).setCurrency("EUR").build();
        BookingConfirmed event = BookingConfirmed.newBuilder()
                .setMetadata(EventMetadata.newBuilder().setEventId(eventId).setEventType("BookingConfirmed")
                        .setOccurredAt(Instant.now()).setProducer("booking-service")
                        .setCorrelationId(UUID.randomUUID().toString()).setCausationId(null).build())
                .setBookingId(bookingId)
                .setTourId(UUID.randomUUID())
                .setCustomerId(customerId)
                .setPaymentId(null)
                .setLines(List.of(BookingLine.newBuilder().setLineId(UUID.randomUUID()).setSegmentId(UUID.randomUUID())
                        .setSupplierType(SupplierType.HOTEL).setSupplierId("HTL-PAR-001").setProductCode("DBL-STD")
                        .setServiceDate(LocalDate.of(2027, 5, 3)).setQuantity(20).setCost(price).setSellPrice(price)
                        .setSupplierReference("CNF-1").setCancellationDeadline(null).build()))
                .setTotalSellPrice(price)
                .setTotalCost(price)
                .build();
        return avro.serialize(TOPIC, event);
    }

    /** Every key ever written to a topic (fresh consumer from offset 0, no group). */
    private List<String> keysIn(String topic) {
        try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaContainer.getBootstrapServers(),
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class))) {
            List<TopicPartition> partitions = consumer.partitionsFor(topic, Duration.ofSeconds(5)).stream()
                    .map(p -> new TopicPartition(topic, p.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions);
            List<String> keys = new java.util.ArrayList<>();
            long deadline = System.currentTimeMillis() + 5000;
            while (partitions.stream().anyMatch(tp -> consumer.position(tp) < end.get(tp))
                    && System.currentTimeMillis() < deadline) {
                consumer.poll(Duration.ofMillis(200)).forEach(r -> keys.add(r.key()));
            }
            return keys;
        }
    }

    private JsonNode notifications(UUID bookingId) {
        return rest.getForObject("/api/v1/notifications?bookingId={id}", JsonNode.class, bookingId);
    }

    private List<JsonNode> parked(String key) {
        JsonNode all = rest.getForObject("/api/v1/admin/dead-letters?status=PARKED", JsonNode.class);
        return java.util.stream.StreamSupport.stream(all.spliterator(), false)
                .filter(l -> key.equals(l.get("messageKey").asText())).toList();
    }

    private JsonNode awaitParked(String key) {
        return await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200))
                .until(() -> parked(key), l -> l.size() == 1).get(0);
    }
}
