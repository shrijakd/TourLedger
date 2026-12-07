package com.tourledger.booking.adapter.in.messaging;

import com.tourledger.booking.application.port.in.HandlePaymentReplyUseCase.PaymentReply;
import com.tourledger.booking.domain.model.Ids.BookingId;
import com.tourledger.events.payment.PaymentCaptured;
import com.tourledger.events.payment.PaymentFailed;
import com.tourledger.events.payment.PaymentRefunded;
import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/**
 * Anti-corruption layer: Avro payment events → the saga's {@link PaymentReply}. Values arrive as raw bytes and are
 * decoded here, so an undecodable message becomes a non-retryable {@link PoisonMessageException} that reaches the
 * dead-letter store byte for byte.
 */
@Component
class PaymentEventDecoder {

    private final KafkaAvroDeserializer avro = new KafkaAvroDeserializer();

    PaymentEventDecoder(@Value("${tourledger.outbox.schema-registry-url}") String registryUrl) {
        avro.configure(Map.of(
                AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, registryUrl,
                KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true), false);
    }

    /** @return the reply, or empty for event types the saga does not need */
    Optional<PaymentReply> decode(String topic, byte[] payload) {
        Object event;
        try {
            event = avro.deserialize(topic, payload);
        } catch (RuntimeException e) {
            throw new PoisonMessageException("cannot decode message on " + topic + ": " + e.getMessage(), e);
        }
        return Optional.ofNullable(switch (event) {
            case PaymentCaptured e -> new PaymentReply.Captured(e.getMetadata().getEventId(),
                    new BookingId(e.getBookingId()), e.getPaymentId());
            case PaymentFailed e -> new PaymentReply.Declined(e.getMetadata().getEventId(),
                    new BookingId(e.getBookingId()), e.getDeclineCode());
            case PaymentRefunded e -> new PaymentReply.Refunded(e.getMetadata().getEventId(),
                    new BookingId(e.getBookingId()), e.getRefundId());
            case null, default -> null;
        });
    }
}
