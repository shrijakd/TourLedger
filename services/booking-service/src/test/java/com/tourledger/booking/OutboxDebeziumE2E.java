package com.tourledger.booking;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.tourledger.commands.payment.ChargeCustomer;
import com.tourledger.events.booking.BookingConfirmed;
import com.tourledger.events.booking.BookingRequested;
import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import org.apache.avro.specific.SpecificRecord;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.kafka.KafkaContainer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Opt-in end-to-end test of the outbox relay: booking-service → Postgres WAL → <b>real Debezium</b> → Kafka.
 * Run with {@code mvn -Pe2e -pl services/booking-service -am verify} (needs ~2.5 GB free for Docker).
 *
 * <p>It uses the files that are committed, not copies: the Postgres init script from {@code infra/postgres/init}
 * (roles, grants, the debezium REPLICATION role) and the connector config from {@code infra/debezium/connectors}
 * (EventRouter, BinaryDataConverter, header placement). So a typo in either breaks this test, not the demo.
 *
 * <p>What it proves, beyond {@link BookingSagaIT} (which only reads the outbox table):
 * <ul>
 *   <li>the publication + grant created by Flyway are enough for Debezium (publication autocreate is disabled);</li>
 *   <li>EventRouter routes each row to its {@code topic} column, keyed by bookingId (per-booking ordering);</li>
 *   <li>the Avro bytes reach Kafka untouched and decode with the schema id the service registered;</li>
 *   <li>headers {@code id} (= metadata.eventId, the consumers' idempotency key) and {@code eventType} are set.</li>
 * </ul>
 * Named *E2E (not *IT) so the default build does not start a Kafka Connect worker.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "tourledger.saga.poll-interval=200ms",
        "tourledger.outbox.schema-registry-url=" + OutboxDebeziumE2E.REGISTRY,
        "tourledger.kafka.partitions=1",
        "tourledger.kafka.replication-factor=1"
})
class OutboxDebeziumE2E {

    static final String REGISTRY = "mock://booking-e2e";
    private static final Path REPO = Path.of("../..").toAbsolutePath().normalize();
    private static final String TOPIC = "tourledger.booking.events";
    private static final String TOUR = "7f3c0000-0000-4000-8000-000000000001";
    private static final String PARIS = "7f3c0000-0000-4000-8000-0000000000a1";

    static final Network network = Network.newNetwork();

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17.12-alpine")
            .withNetwork(network)
            .withNetworkAliases("postgres")                       // = database.hostname in the connector JSON
            .withUsername("postgres").withPassword("postgres").withDatabaseName("postgres")
            .withCopyToContainer(Transferable.of(read("infra/postgres/init/01-create-databases.sql")),
                    "/docker-entrypoint-initdb.d/01-create-databases.sql")
            .withCommand("postgres", "-c", "wal_level=logical", "-c", "fsync=off");

    static final KafkaContainer kafka = new KafkaContainer("apache/kafka-native:4.3.2")
            .withNetwork(network)
            .withListener("kafka:19092");                         // in-network listener for Connect

    static final GenericContainer<?> connect = new GenericContainer<>("quay.io/debezium/connect:3.7.1.Final")
            .withNetwork(network)
            .withEnv(Map.of(
                    "BOOTSTRAP_SERVERS", "kafka:19092",
                    "GROUP_ID", "e2e-connect",
                    "CONFIG_STORAGE_TOPIC", "_connect-configs",
                    "OFFSET_STORAGE_TOPIC", "_connect-offsets",
                    "STATUS_STORAGE_TOPIC", "_connect-status",
                    "CONNECT_CONFIG_STORAGE_REPLICATION_FACTOR", "1",
                    "CONNECT_OFFSET_STORAGE_REPLICATION_FACTOR", "1",
                    "CONNECT_STATUS_STORAGE_REPLICATION_FACTOR", "1",
                    "HEAP_OPTS", "-Xms128m -Xmx512m"))
            .withExposedPorts(8083)
            .dependsOn(kafka, postgres)
            .waitingFor(Wait.forHttp("/connectors").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(3)));

    static final WireMockServer supplier = new WireMockServer(options().dynamicPort());

    static {
        Stream.of(postgres, kafka).parallel().forEach(GenericContainer::start);
        connect.start();
        supplier.start();
        supplier.stubFor(put(urlPathMatching("/api/v1/holds/.*"))
                .willReturn(okJson("{\"holdId\":\"" + UUID.randomUUID() + "\",\"status\":\"HELD\"}").withStatus(201)));
        supplier.stubFor(post(urlPathMatching("/api/v1/holds/.*/confirm"))
                .willReturn(okJson("{\"status\":\"CONFIRMED\",\"confirmationRef\":\"CNF-E2E\"}")));
    }

    @DynamicPropertySource
    static void wiring(DynamicPropertyRegistry registry) {
        // the service connects as its own role to its own database, exactly like in docker compose
        registry.add("spring.datasource.url", () -> "jdbc:postgresql://%s:%d/booking_db"
                .formatted(postgres.getHost(), postgres.getMappedPort(5432)));
        registry.add("spring.datasource.username", () -> "booking");
        registry.add("spring.datasource.password", () -> "booking");
        registry.add("tourledger.supplier-client.base-url", supplier::baseUrl);
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);   // payment replies
    }

    @AfterAll
    static void stop() {
        supplier.stop();
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcClient jdbc;

    private FakePaymentService payments;

    @Test
    void bookingEventsTravelFromTheOutboxTableToKafkaThroughDebezium() throws Exception {
        registerConnector();   // after Flyway ran (context is up): the publication and the grant exist now
        payments = new FakePaymentService(jdbc, kafka.getBootstrapServers(), REGISTRY);

        String bookingId = requestBooking();
        await().atMost(Duration.ofSeconds(30)).until(
                () -> rest.getForObject("/api/v1/bookings/{id}", JsonNode.class, bookingId).get("status").asText(),
                "CONFIRMED"::equals);

        payments.close();
        List<ConsumerRecord<String, byte[]>> records = consume(TOPIC, bookingId, 2);

        KafkaAvroDeserializer avro = new KafkaAvroDeserializer();
        avro.configure(Map.of(AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, REGISTRY,
                KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true), false);
        List<SpecificRecord> events = records.stream()
                .map(r -> (SpecificRecord) avro.deserialize(TOPIC, r.value())).toList();

        assertThat(events).extracting(e -> e.getSchema().getName())
                .containsExactly("BookingRequested", "BookingConfirmed");
        BookingRequested requested = (BookingRequested) events.get(0);
        BookingConfirmed confirmed = (BookingConfirmed) events.get(1);
        assertThat(confirmed.getBookingId().toString()).isEqualTo(bookingId);

        assertThat(records).allSatisfy(r -> assertThat(r.key()).isEqualTo(bookingId));
        assertThat(header(records.get(0), "eventType")).isEqualTo("BookingRequested");
        assertThat(header(records.get(1), "eventType")).isEqualTo("BookingConfirmed");
        assertThat(header(records.get(0), "id")).isEqualTo(requested.getMetadata().getEventId().toString());
        assertThat(header(records.get(1), "id")).isEqualTo(confirmed.getMetadata().getEventId().toString());

        // the bytes on Kafka are exactly the bytes the service committed: nothing re-encoded on the way
        byte[] stored = jdbc.sql("SELECT payload FROM outbox WHERE id = :id")
                .param("id", confirmed.getMetadata().getEventId()).query(byte[].class).single();
        assertThat(records.get(1).value()).isEqualTo(stored);

        // commands travel the same way: the same connector routes ChargeCustomer to the payment commands topic
        List<ConsumerRecord<String, byte[]>> commands = consume(FakePaymentService.COMMANDS, bookingId, 1);
        assertThat(header(commands.getFirst(), "eventType")).isEqualTo("ChargeCustomer");
        ChargeCustomer charge = (ChargeCustomer) avro.deserialize(FakePaymentService.COMMANDS, commands.getFirst().value());
        assertThat(charge.getIdempotencyKey()).endsWith(":charge");
    }

    private void registerConnector() throws IOException {
        String base = "http://%s:%d".formatted(connect.getHost(), connect.getMappedPort(8083));
        RestClient.create(base).put().uri("/connectors/booking-outbox/config")
                .contentType(MediaType.APPLICATION_JSON)
                .body(read("infra/debezium/connectors/booking-outbox.json"))
                .retrieve().toBodilessEntity();

        // snapshot.mode=no_data: only changes after the slot exists are captured, so wait for an active slot
        await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(500)).until(() -> jdbc.sql("""
                        SELECT count(*) FROM pg_replication_slots
                         WHERE slot_name = 'booking_outbox_slot' AND active
                        """).query(Integer.class).single() == 1);
    }

    private String requestBooking() {
        Map<String, Object> line = Map.of("segmentId", PARIS, "supplierType", "HOTEL", "supplierId", "HTL-PAR-001",
                "productCode", "HTL-E2E", "serviceDate", "2027-05-03", "quantity", 2,
                "unitCost", Map.of("amount", "100.00", "currency", "EUR"),
                "unitSellPrice", Map.of("amount", "130.00", "currency", "EUR"),
                "cancellationPolicy", Map.of("freeCancellationWorkingDays", 3, "penaltyPercentAfterDeadline", 50));
        Map<String, Object> body = Map.of("tourId", TOUR, "customerId", "agency-42", "paymentMethodToken", "tok_visa",
                "lines", List.of(line));
        HttpHeaders headers = new HttpHeaders();
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        return rest.exchange("/api/v1/bookings", HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class)
                .getBody().get("bookingId").asText();
    }

    private static List<ConsumerRecord<String, byte[]>> consume(String topic, String key, int expected) {
        Map<String, Object> config = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "e2e-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        List<ConsumerRecord<String, byte[]>> found = new ArrayList<>();
        try (KafkaConsumer<String, byte[]> consumer =
                     new KafkaConsumer<>(config, new StringDeserializer(), new ByteArrayDeserializer())) {
            consumer.subscribe(List.of(topic));   // auto-created by the broker on Debezium's first write
            await().atMost(Duration.ofSeconds(60)).until(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(r -> {
                    if (key.equals(r.key())) {
                        found.add(r);
                    }
                });
                return found.size() >= expected;
            });
        }
        return found;
    }

    private static String header(ConsumerRecord<?, ?> record, String name) {
        Header h = record.headers().lastHeader(name);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    private static String read(String repoRelative) {
        try {
            return Files.readString(REPO.resolve(repoRelative));
        } catch (IOException e) {
            throw new IllegalStateException("run from the module directory; missing " + repoRelative, e);
        }
    }
}
