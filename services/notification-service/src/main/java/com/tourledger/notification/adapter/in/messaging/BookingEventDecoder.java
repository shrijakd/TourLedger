package com.tourledger.notification.adapter.in.messaging;

import com.tourledger.events.booking.BookingCancelled;
import com.tourledger.events.booking.BookingConfirmed;
import com.tourledger.events.booking.BookingFailed;
import com.tourledger.events.booking.BookingRequested;
import com.tourledger.events.common.Money;
import com.tourledger.notification.domain.model.BookingNotice;
import com.tourledger.notification.domain.model.NotificationType;
import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.Map;
import java.util.Optional;

/**
 * Anti-corruption layer: Avro wire format → {@link BookingNotice}. Values arrive as raw bytes and are decoded here
 * (not by the Kafka deserializer), so an undecodable message becomes a clean, non-retryable {@link
 * PoisonMessageException} that reaches the dead-letter store byte for byte, instead of a deserializer error loop.
 */
@Component
class BookingEventDecoder {

    private final KafkaAvroDeserializer avro = new KafkaAvroDeserializer();

    BookingEventDecoder(@Value("${tourledger.notification.schema-registry-url:http://localhost:8081}") String registryUrl) {
        avro.configure(Map.of(
                AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, registryUrl,
                KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true), false);
    }

    /**
     * @return the notice, or empty for event types this consumer does not care about (a topic carries several
     *         types and new ones may be added any time: ignoring unknown types is what makes that safe)
     */
    Optional<BookingNotice> decode(String topic, byte[] payload) {
        Object event;
        try {
            event = avro.deserialize(topic, payload);
        } catch (RuntimeException e) {
            throw new PoisonMessageException("cannot decode message on " + topic + ": " + e.getMessage(), e);
        }
        return Optional.ofNullable(switch (event) {
            case BookingRequested e -> new BookingNotice(e.getMetadata().getEventId(), NotificationType.BOOKING_RECEIVED,
                    e.getBookingId(), e.getCustomerId(), e.getMetadata().getOccurredAt(), format(e.getTotalSellPrice()));
            case BookingConfirmed e -> new BookingNotice(e.getMetadata().getEventId(), NotificationType.BOOKING_CONFIRMED,
                    e.getBookingId(), e.getCustomerId(), e.getMetadata().getOccurredAt(), format(e.getTotalSellPrice()));
            case BookingFailed e -> new BookingNotice(e.getMetadata().getEventId(), NotificationType.BOOKING_FAILED,
                    e.getBookingId(), e.getCustomerId(), e.getMetadata().getOccurredAt(), describe(e.getReasonCode()));
            case BookingCancelled e -> new BookingNotice(e.getMetadata().getEventId(), NotificationType.BOOKING_CANCELLED,
                    e.getBookingId(), e.getCustomerId(), e.getMetadata().getOccurredAt(),
                    e.getSupplierPenalty().getAmountMinor() == 0
                            ? "Refund: " + format(e.getCustomerRefund()) + "."
                            : "Refund: " + format(e.getCustomerRefund()) + " (supplier cancellation fees of "
                                    + format(e.getSupplierPenalty()) + " apply).");
            case null, default -> null;
        });
    }

    private static String format(Money m) {
        int digits = Currency.getInstance(m.getCurrency()).getDefaultFractionDigits();
        return m.getCurrency() + " " + BigDecimal.valueOf(m.getAmountMinor(), digits).toPlainString();
    }

    /** Customers get a sentence, not an internal code; support sees the code in the booking. */
    private static String describe(String reasonCode) {
        return switch (reasonCode) {
            case "SUPPLIER_REJECTED" -> "a supplier had no availability";
            case "SUPPLIER_CONFIRM_REFUSED" -> "a supplier could not confirm in time";
            case "SAGA_DEADLINE_EXCEEDED" -> "our suppliers did not answer in time";
            case "PAYMENT_DECLINED" -> "the payment was declined";
            default -> "a technical problem";
        };
    }
}
