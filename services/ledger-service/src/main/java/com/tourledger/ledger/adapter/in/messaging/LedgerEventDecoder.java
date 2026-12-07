package com.tourledger.ledger.adapter.in.messaging;

import com.tourledger.events.booking.BookingCancelled;
import com.tourledger.events.booking.BookingConfirmed;
import com.tourledger.events.payment.PaymentCaptured;
import com.tourledger.events.payment.PaymentRefunded;
import com.tourledger.kernel.money.Money;
import com.tourledger.ledger.application.port.in.RecordLedgerEventUseCase.LedgerEvent;
import com.tourledger.ledger.application.port.in.RecordLedgerEventUseCase.CancelledLine;
import com.tourledger.ledger.application.port.in.RecordLedgerEventUseCase.Line;
import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/**
 * Anti-corruption layer: Avro → ledger facts. Only facts that move money are mapped; everything else on the topics
 * (BookingRequested, PaymentFailed, ...) is ignored.
 */
@Component
class LedgerEventDecoder {

    private final KafkaAvroDeserializer avro = new KafkaAvroDeserializer();

    LedgerEventDecoder(@Value("${tourledger.outbox.schema-registry-url:http://localhost:8081}") String registryUrl) {
        avro.configure(Map.of(
                AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, registryUrl,
                KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true), false);
    }

    Optional<LedgerEvent> decode(String topic, byte[] payload) {
        Object event;
        try {
            event = avro.deserialize(topic, payload);
        } catch (RuntimeException e) {
            throw new PoisonMessageException("cannot decode message on " + topic + ": " + e.getMessage(), e);
        }
        return Optional.ofNullable(switch (event) {
            case PaymentCaptured e -> new com.tourledger.ledger.application.port.in.RecordLedgerEventUseCase.PaymentCaptured(
                    e.getMetadata().getEventId(), e.getPaymentId(), e.getBookingId(), money(e.getAmount()),
                    e.getPspReference(), e.getMetadata().getOccurredAt());
            case PaymentRefunded e -> new com.tourledger.ledger.application.port.in.RecordLedgerEventUseCase.PaymentRefunded(
                    e.getMetadata().getEventId(), e.getRefundId(), e.getBookingId(), money(e.getAmount()),
                    e.getPspReference(), e.getMetadata().getOccurredAt());
            case BookingConfirmed e -> new com.tourledger.ledger.application.port.in.RecordLedgerEventUseCase.BookingConfirmed(
                    e.getMetadata().getEventId(), e.getBookingId(), money(e.getTotalSellPrice()),
                    e.getLines().stream().map(l -> new Line(l.getSupplierId(), l.getSupplierCountry(),
                            money(l.getCost()))).toList(),
                    e.getMetadata().getOccurredAt());
            case BookingCancelled e -> new com.tourledger.ledger.application.port.in.RecordLedgerEventUseCase.BookingCancelled(
                    e.getMetadata().getEventId(), e.getBookingId(), money(e.getCustomerRefund()),
                    e.getLines().stream().map(l -> new CancelledLine(l.getSupplierId(), money(l.getCost()),
                            money(l.getPenalty()))).toList(),
                    e.getMetadata().getOccurredAt());
            case null, default -> null;
        });
    }

    private static Money money(com.tourledger.events.common.Money m) {
        return Money.ofMinor(m.getAmountMinor(), m.getCurrency());
    }
}
