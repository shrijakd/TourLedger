package com.tourledger.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.tourledger.commands.payment.ChargeCustomer;
import com.tourledger.commands.payment.RefundPayment;
import com.tourledger.events.common.EventMetadata;
import com.tourledger.events.common.Money;
import com.tourledger.events.payment.PaymentCaptured;
import com.tourledger.events.payment.PaymentFailed;
import com.tourledger.events.payment.PaymentRefunded;
import com.tourledger.payment.adapter.out.psp.PspSimulation;
import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.subject.TopicRecordNameStrategy;
import org.apache.avro.specific.SpecificRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.kafka.KafkaContainer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * payment-service end to end on real Kafka and Postgres: commands arrive as Avro on
 * {@code tourledger.payment.commands} exactly like the booking saga sends them; replies are read from the outbox
 * table (Debezium is covered by booking's opt-in E2E test). The PSP simulator is switched between healthy, outage
 * and lost-response modes per test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "tourledger.outbox.schema-registry-url=" + TestcontainersConfiguration.REGISTRY,
        "tourledger.kafka.partitions=1",
        "tourledger.kafka.replication-factor=1",
        "tourledger.kafka.blocking-retry-max-elapsed=2s",
        "tourledger.payment.processing.initial-backoff=200ms",
        "tourledger.payment.processing.max-backoff=500ms",
        "tourledger.payment.processing.lease=5s",
        "tourledger.payment.recovery.interval=200ms",
        "tourledger.payment.psp-simulator.latency=0ms",
        "management.otlp.tracing.export.enabled=false"
})
@AutoConfigureObservability
@Import(TestcontainersConfiguration.class)
class PaymentCommandsIT {

    private static final String COMMANDS = "tourledger.payment.commands";
    private static final String EVENTS = "tourledger.payment.events";
    private static final Duration WAIT = Duration.ofSeconds(20);

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PspSimulation psp;

    @Autowired
    private KafkaContainer kafka;

    private KafkaProducer<String, byte[]> producer;
    private final KafkaAvroSerializer serializer = new KafkaAvroSerializer();
    private final KafkaAvroDeserializer deserializer = new KafkaAvroDeserializer();

    @BeforeEach
    void setUp() {
        psp.update(new PspSimulation.Settings(0, 0, Duration.ZERO));
        producer = new KafkaProducer<>(Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ProducerConfig.ACKS_CONFIG, "all"), new StringSerializer(), new ByteArraySerializer());
        serializer.configure(Map.of(AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, TestcontainersConfiguration.REGISTRY,
                AbstractKafkaSchemaSerDeConfig.VALUE_SUBJECT_NAME_STRATEGY, TopicRecordNameStrategy.class.getName()),
                false);
        deserializer.configure(Map.of(AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, TestcontainersConfiguration.REGISTRY,
                KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true), false);
    }

    @AfterEach
    void tearDown() {
        psp.update(new PspSimulation.Settings(0, 0, Duration.ZERO));
        producer.close();
    }

    @Test
    void probesAndOpenApiAreUp() {
        assertThat(rest.getForObject("/actuator/health/readiness", String.class)).contains("\"UP\"");
        assertThat(rest.getForObject("/v3/api-docs", String.class))
                .contains("/api/v1/reports/settlements").contains("/api/v1/admin/psp-simulation");
    }

    @Test
    void redeliveredChargeCommandChargesOnceAndRepliesOnce() {
        UUID booking = UUID.randomUUID();
        String key = UUID.randomUUID() + ":charge";
        send(booking, charge(key, booking, 45_000, "tok_visa"));
        send(booking, charge(key, booking, 45_000, "tok_visa"));   // redelivery: new eventId, same key
        drain();

        Map<String, Object> payment = awaitPayment(key, "CAPTURED");
        assertThat(count("SELECT count(*) FROM payment WHERE booking_id = :id", booking)).isEqualTo(1);
        assertThat(pspTransactions(key)).isEqualTo(1);

        List<SpecificRecord> events = events(booking);
        assertThat(events).hasSize(1);
        PaymentCaptured captured = (PaymentCaptured) events.getFirst();
        assertThat(captured.getPaymentId()).isEqualTo(payment.get("id"));
        assertThat(captured.getPspReference()).isEqualTo(payment.get("psp_reference"));
        assertThat(captured.getAmount().getAmountMinor()).isEqualTo(45_000);
        assertThat(captured.getMetadata().getCorrelationId()).isEqualTo(key.substring(0, key.indexOf(':')));
        assertThat(outboxKeys(booking)).containsOnly(booking.toString());   // Kafka key = bookingId
    }

    @Test
    void declineTokenRepliesPaymentFailedWithTheCode() {
        UUID booking = UUID.randomUUID();
        String key = UUID.randomUUID() + ":charge";
        send(booking, charge(key, booking, 10_000, "tok_decline_insufficient_funds"));

        Map<String, Object> payment = awaitPayment(key, "DECLINED");
        assertThat(payment.get("decline_code")).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(events(booking)).singleElement().isInstanceOfSatisfying(PaymentFailed.class,
                f -> assertThat(f.getDeclineCode()).isEqualTo("INSUFFICIENT_FUNDS"));
    }

    @Test
    void lostResponseIsResolvedByAStatusLookupNotBySecondCharge() {
        psp.update(new PspSimulation.Settings(0, 1.0, Duration.ZERO));   // PSP charges, then the response is lost
        UUID booking = UUID.randomUUID();
        String key = UUID.randomUUID() + ":charge";
        send(booking, charge(key, booking, 20_000, "tok_visa"));

        Map<String, Object> payment = awaitPayment(key, "CAPTURED");
        assertThat((Integer) payment.get("attempts")).isEqualTo(2);       // call (lost) + lookup (found it)
        assertThat(pspTransactions(key)).isEqualTo(1);                     // the customer was charged ONCE
        assertThat(payment.get("psp_reference")).isEqualTo(jdbc.sql(
                "SELECT psp_reference FROM psp_simulator_transaction WHERE idempotency_key = :k")
                .param("k", key).query(String.class).single());
        assertThat(events(booking)).singleElement().isInstanceOf(PaymentCaptured.class);
    }

    @Test
    void pspOutageKeepsThePaymentPendingAndVisibleUntilThePspIsBack() {
        psp.update(new PspSimulation.Settings(1.0, 0, Duration.ZERO));
        UUID booking = UUID.randomUUID();
        String key = UUID.randomUUID() + ":charge";
        send(booking, charge(key, booking, 30_000, "tok_visa"));

        await().atMost(WAIT).until(() -> payment(key), p -> p != null && (Integer) p.get("attempts") >= 2);
        Map<String, Object> pending = payment(key);
        assertThat(pending.get("status")).isEqualTo("PENDING");                       // never "declined" by guessing
        assertThat((String) pending.get("last_error")).contains("outage");
        assertThat(pspTransactions(key)).isZero();
        assertThat(events(booking)).isEmpty();

        JsonNode unresolved = rest.getForObject("/api/v1/payments/unresolved?olderThan=PT0S", JsonNode.class);
        assertThat(unresolved.get("count").asInt()).isPositive();
        assertThat(unresolved.get("payments").findValuesAsText("bookingId")).contains(booking.toString());

        psp.update(new PspSimulation.Settings(0, 0, Duration.ZERO));
        awaitPayment(key, "CAPTURED");
        assertThat(pspTransactions(key)).isEqualTo(1);
        assertThat(events(booking)).singleElement().isInstanceOf(PaymentCaptured.class);
    }

    @Test
    void refundReturnsTheMoneyOnceAndAppearsInTheSettlementReport() {
        UUID booking = UUID.randomUUID();
        String saga = UUID.randomUUID().toString();
        send(booking, charge(saga + ":charge", booking, 50_000, "tok_visa"));
        Map<String, Object> payment = awaitPayment(saga + ":charge", "CAPTURED");
        UUID paymentId = (UUID) payment.get("id");

        RefundPayment refund = refund(saga + ":refund", booking, paymentId, 50_000);
        send(booking, refund);
        send(booking, refund(saga + ":refund", booking, paymentId, 50_000));   // redelivered
        drain();

        awaitPayment(saga + ":charge", "REFUNDED");
        assertThat(count("SELECT count(*) FROM refund WHERE payment_id = :id", paymentId)).isEqualTo(1);
        assertThat(pspTransactions(saga + ":refund")).isEqualTo(1);
        List<SpecificRecord> events = events(booking);
        assertThat(events).hasSize(2);
        PaymentRefunded refunded = (PaymentRefunded) events.get(1);
        assertThat(refunded.getPaymentId()).isEqualTo(paymentId);
        assertThat(refunded.getAmount().getAmountMinor()).isEqualTo(50_000);

        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        JsonNode report = rest.getForObject("/api/v1/reports/settlements?date=" + today, JsonNode.class);
        List<JsonNode> lines = report.get("lines").findParents("bookingId").stream()
                .filter(l -> l.get("bookingId").asText().equals(booking.toString())).toList();
        assertThat(lines).extracting(l -> l.get("type").asText()).containsExactlyInAnyOrder("CHARGE", "REFUND");
        assertThat(lines).extracting(l -> l.get("pspReference").asText())
                .containsExactlyInAnyOrder((String) payment.get("psp_reference"), refunded.getPspReference());
    }

    @Test
    void reusedKeyOrSecondChargeIsDeadLetteredAndNeverCharged() {
        UUID booking = UUID.randomUUID();
        String key = UUID.randomUUID() + ":charge";
        send(booking, charge(key, booking, 10_000, "tok_visa"));
        awaitPayment(key, "CAPTURED");

        send(booking, charge(key, booking, 99_999, "tok_visa"));                          // same key, other amount
        String otherKey = UUID.randomUUID() + ":charge";
        send(booking, charge(otherKey, booking, 10_000, "tok_visa"));                     // same booking, other key

        await().atMost(WAIT).until(() -> deadLetters(booking.toString()), l -> l.size() == 2);
        assertThat(deadLetters(booking.toString())).anySatisfy(l -> assertThat(l).contains("IdempotencyKeyReuse"))
                .anySatisfy(l -> assertThat(l).contains("already has a live charge"));
        assertThat(pspTransactions(key)).isEqualTo(1);
        assertThat(pspTransactions(otherKey)).isZero();
        assertThat(payment(otherKey)).isNull();
        assertThat(events(booking)).hasSize(1);
    }

    @Test
    void poisonCommandIsDeadLetteredWithoutBlockingThePartition() {
        String key = "poison-" + UUID.randomUUID();
        producer.send(new ProducerRecord<>(COMMANDS, key, "not avro".getBytes(StandardCharsets.UTF_8)));
        producer.flush();

        UUID booking = UUID.randomUUID();
        String chargeKey = UUID.randomUUID() + ":charge";
        send(booking, charge(chargeKey, booking, 10_000, "tok_visa"));
        awaitPayment(chargeKey, "CAPTURED");

        await().atMost(WAIT).until(() -> deadLetters(key), l -> l.size() == 1);
        assertThat(deadLetters(key).getFirst()).contains("PoisonMessageException");
    }

    // ---------------------------------------------------------------------------------------------------------

    /** Partitions are ordered: once a marker command behind earlier ones is done, the earlier ones were handled. */
    private void drain() {
        UUID booking = UUID.randomUUID();
        String key = "marker-" + UUID.randomUUID();
        send(booking, charge(key, booking, 100, "tok_visa"));
        awaitPayment(key, "CAPTURED");
    }

    private ChargeCustomer charge(String key, UUID booking, long amountMinor, String token) {
        return ChargeCustomer.newBuilder()
                .setMetadata(metadata("ChargeCustomer", key))
                .setIdempotencyKey(key)
                .setBookingId(booking)
                .setCustomerId("agency-42")
                .setAmount(eur(amountMinor))
                .setPaymentMethodToken(token)
                .build();
    }

    private RefundPayment refund(String key, UUID booking, UUID paymentId, long amountMinor) {
        return RefundPayment.newBuilder()
                .setMetadata(metadata("RefundPayment", key))
                .setIdempotencyKey(key)
                .setBookingId(booking)
                .setPaymentId(paymentId)
                .setAmount(eur(amountMinor))
                .setReason("PAYMENT_DECLINED")
                .build();
    }

    private static EventMetadata metadata(String type, String key) {
        return EventMetadata.newBuilder()
                .setEventId(UUID.randomUUID())
                .setEventType(type)
                .setOccurredAt(Instant.now())
                .setProducer("booking-service")
                .setCorrelationId(key.contains(":") ? key.substring(0, key.indexOf(':')) : key)
                .build();
    }

    private static Money eur(long minor) {
        return Money.newBuilder().setAmountMinor(minor).setCurrency("EUR").build();
    }

    // ------------------------------------------------------------------ Phase 6: observability (ADR-0019)

    @Test
    void theReplyContinuesTheTraceOfTheCommand() {
        String traceId = UUID.randomUUID().toString().replace("-", "");
        UUID booking = UUID.randomUUID();
        String key = UUID.randomUUID() + ":charge";
        ProducerRecord<String, byte[]> command = new ProducerRecord<>(COMMANDS, booking.toString(),
                serializer.serialize(COMMANDS, charge(key, booking, 12_300, "tok_visa")));
        // what Debezium puts on the record from booking's outbox row
        command.headers().add("traceparent", ("00-" + traceId + "-b7ad6b7169203331-01").getBytes(StandardCharsets.UTF_8));
        producer.send(command);
        producer.flush();

        awaitPayment(key, "CAPTURED");
        // listener span → after-commit kick (Boot's executor, context handed over) → PSP call → outbox row
        String traceparent = jdbc.sql("SELECT traceparent FROM outbox WHERE aggregate_id = :id")
                .param("id", booking.toString()).query(String.class).single();
        assertThat(traceparent).matches("00-" + traceId + "-[0-9a-f]{16}-01").doesNotContain("b7ad6b7169203331");

        await().atMost(WAIT).untilAsserted(() -> assertThat(rest.getForObject("/actuator/prometheus", String.class))
                .containsPattern("tourledger_psp_calls_seconds_count\\{[^}]*operation=\"charge\"[^}]*outcome=\"captured\"")
                .containsPattern("tourledger_payments_pending\\{[^}]*kind=\"refund\"")
                .contains("tourledger_payments_pending_oldest_age_seconds", "tourledger_dead_letters_parked")
                .containsPattern("spring_kafka_listener_seconds_count\\{"));
    }

    private void send(UUID booking, SpecificRecord command) {
        producer.send(new ProducerRecord<>(COMMANDS, booking.toString(), serializer.serialize(COMMANDS, command)));
        producer.flush();
    }

    private Map<String, Object> awaitPayment(String key, String status) {
        return await().atMost(WAIT).until(() -> payment(key), p -> p != null && status.equals(p.get("status")));
    }

    private Map<String, Object> payment(String key) {
        return jdbc.sql("SELECT * FROM payment WHERE idempotency_key = :k").param("k", key)
                .query().listOfRows().stream().findFirst().orElse(null);
    }

    private long pspTransactions(String key) {
        return count("SELECT count(*) FROM psp_simulator_transaction WHERE idempotency_key = :id", key);
    }

    private long count(String sql, Object id) {
        return jdbc.sql(sql).param("id", id).query(Long.class).single();
    }

    private List<SpecificRecord> events(UUID booking) {
        return jdbc.sql("SELECT payload FROM outbox WHERE aggregate_id = :id AND topic = :topic ORDER BY created_at")
                .param("id", booking.toString())
                .param("topic", EVENTS)
                .query((rs, i) -> (SpecificRecord) deserializer.deserialize(EVENTS, rs.getBytes("payload")))
                .list();
    }

    private List<String> outboxKeys(UUID booking) {
        return jdbc.sql("SELECT aggregate_id FROM outbox WHERE aggregate_id = :id").param("id", booking.toString())
                .query(String.class).list();
    }

    /** error class + message of each parked dead letter with this Kafka key. */
    private List<String> deadLetters(String messageKey) {
        return jdbc.sql("SELECT coalesce(error_class, '') || ' ' || coalesce(error_message, '') FROM dead_letter "
                        + "WHERE message_key = :k AND status = 'PARKED'")
                .param("k", messageKey).query(String.class).list();
    }
}
