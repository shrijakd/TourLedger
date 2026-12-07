package com.tourledger.booking;

import com.tourledger.commands.payment.ChargeCustomer;
import com.tourledger.commands.payment.RefundPayment;
import com.tourledger.events.common.EventMetadata;
import com.tourledger.events.payment.PaymentCaptured;
import com.tourledger.events.payment.PaymentFailed;
import com.tourledger.events.payment.PaymentRefunded;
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
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Stands in for payment-service in booking ITs. There is no Debezium here, so it reads the commands straight from
 * booking's outbox table, and answers on {@code tourledger.payment.events} the way payment-service does:
 * <ul>
 *   <li>token {@code tok_decline_<code>} → PaymentFailed(CODE); any other token → PaymentCaptured;</li>
 *   <li>RefundPayment → PaymentRefunded;</li>
 *   <li>idempotent by command key: the same key always gets the same reply (same eventId);</li>
 *   <li>every reply is sent TWICE: Kafka is at-least-once, the saga must not care;</li>
 *   <li>the command row's {@code traceparent} goes on the reply as a header, as Debezium + payment-service would
 *       do (the real reply comes from a child span, but carries the same trace id).</li>
 * </ul>
 * {@link #setDown(boolean)} simulates payment-service being unavailable (commands pile up, no replies).
 */
final class FakePaymentService implements AutoCloseable {

    static final String COMMANDS = "tourledger.payment.commands";
    static final String EVENTS = "tourledger.payment.events";

    private final JdbcClient jdbc;
    private final KafkaProducer<String, byte[]> producer;
    private final KafkaAvroSerializer serializer = new KafkaAvroSerializer();
    private final KafkaAvroDeserializer deserializer = new KafkaAvroDeserializer();
    private final Set<UUID> handledRows = ConcurrentHashMap.newKeySet();
    private final Map<String, SpecificRecord> repliesByKey = new ConcurrentHashMap<>();
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean down;

    FakePaymentService(JdbcClient jdbc, String bootstrapServers, String registryUrl) {
        this.jdbc = jdbc;
        this.producer = new KafkaProducer<>(Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                ProducerConfig.ACKS_CONFIG, "all"), new StringSerializer(), new ByteArraySerializer());
        serializer.configure(Map.of(AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, registryUrl,
                AbstractKafkaSchemaSerDeConfig.VALUE_SUBJECT_NAME_STRATEGY, TopicRecordNameStrategy.class.getName()),
                false);
        deserializer.configure(Map.of(AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, registryUrl,
                KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true), false);
        poller.scheduleWithFixedDelay(this::answerNewCommands, 100, 100, TimeUnit.MILLISECONDS);
    }

    void setDown(boolean down) {
        this.down = down;
    }

    /** Publishes raw bytes on the reply topic, e.g. a poison message. */
    void sendRaw(String key, byte[] value) {
        producer.send(new ProducerRecord<>(EVENTS, key, value));
        producer.flush();
    }

    private void answerNewCommands() {
        if (down) {
            return;
        }
        try {
            jdbc.sql("SELECT id, aggregate_id, payload, traceparent FROM outbox WHERE topic = :topic ORDER BY created_at")
                    .param("topic", COMMANDS)
                    .query((rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getString("aggregate_id"),
                            rs.getBytes("payload"), rs.getString("traceparent")))
                    .list()
                    .stream()
                    .filter(row -> handledRows.add(row.id()))
                    .forEach(this::answer);
        } catch (RuntimeException e) {
            // context shutting down, or a transient DB issue: try again on the next tick
        }
    }

    private void answer(Row row) {
        Object command = deserializer.deserialize(COMMANDS, row.payload());
        SpecificRecord reply = switch (command) {
            case ChargeCustomer c -> repliesByKey.computeIfAbsent(c.getIdempotencyKey(), k -> chargeReply(c));
            case RefundPayment r -> repliesByKey.computeIfAbsent(r.getIdempotencyKey(), k -> refundReply(r));
            default -> throw new IllegalStateException("unexpected command " + command);
        };
        byte[] bytes = serializer.serialize(EVENTS, reply);
        producer.send(reply(row, bytes));
        producer.send(reply(row, bytes));   // at-least-once: a duplicate
        producer.flush();
    }

    private static ProducerRecord<String, byte[]> reply(Row row, byte[] bytes) {
        ProducerRecord<String, byte[]> record = new ProducerRecord<>(EVENTS, row.bookingId(), bytes);
        if (row.traceparent() != null) {
            record.headers().add("traceparent", row.traceparent().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return record;
    }

    private static SpecificRecord chargeReply(ChargeCustomer c) {
        String token = c.getPaymentMethodToken();
        if (token.startsWith("tok_decline_")) {
            return PaymentFailed.newBuilder()
                    .setMetadata(metadata("PaymentFailed", c.getMetadata()))
                    .setBookingId(c.getBookingId())
                    .setCustomerId(c.getCustomerId())
                    .setAmount(c.getAmount())
                    .setDeclineCode(token.substring("tok_decline_".length()).toUpperCase(Locale.ROOT))
                    .build();
        }
        return PaymentCaptured.newBuilder()
                .setMetadata(metadata("PaymentCaptured", c.getMetadata()))
                .setPaymentId(UUID.randomUUID())
                .setBookingId(c.getBookingId())
                .setCustomerId(c.getCustomerId())
                .setAmount(c.getAmount())
                .setPspReference("psp_" + UUID.randomUUID())
                .build();
    }

    private static SpecificRecord refundReply(RefundPayment r) {
        return PaymentRefunded.newBuilder()
                .setMetadata(metadata("PaymentRefunded", r.getMetadata()))
                .setRefundId(UUID.randomUUID())
                .setPaymentId(r.getPaymentId())
                .setBookingId(r.getBookingId())
                .setAmount(r.getAmount())
                .setPspReference("psp_rf_" + UUID.randomUUID())
                .build();
    }

    private static EventMetadata metadata(String type, EventMetadata cause) {
        return EventMetadata.newBuilder()
                .setEventId(UUID.randomUUID())
                .setEventType(type)
                .setOccurredAt(Instant.now())
                .setProducer("fake-payment-service")
                .setCorrelationId(cause.getCorrelationId())
                .setCausationId(cause.getEventId().toString())
                .build();
    }

    @Override
    public void close() {
        poller.shutdownNow();
        producer.close();
    }

    private record Row(UUID id, String bookingId, byte[] payload, String traceparent) {
    }
}
