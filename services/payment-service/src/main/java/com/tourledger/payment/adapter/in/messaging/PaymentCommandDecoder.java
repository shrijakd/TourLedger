package com.tourledger.payment.adapter.in.messaging;

import com.tourledger.commands.payment.ChargeCustomer;
import com.tourledger.commands.payment.RefundPayment;
import com.tourledger.kernel.money.Money;
import com.tourledger.payment.application.port.in.HandlePaymentCommandUseCase.Charge;
import com.tourledger.payment.application.port.in.HandlePaymentCommandUseCase.PaymentCommand;
import com.tourledger.payment.application.port.in.HandlePaymentCommandUseCase.Refund;
import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/** Anti-corruption layer: Avro commands → use-case commands. Unknown command types are ignored (forward compatible). */
@Component
class PaymentCommandDecoder {

    private final KafkaAvroDeserializer avro = new KafkaAvroDeserializer();

    PaymentCommandDecoder(@Value("${tourledger.outbox.schema-registry-url:http://localhost:8081}") String registryUrl) {
        avro.configure(Map.of(
                AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, registryUrl,
                KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true), false);
    }

    Optional<PaymentCommand> decode(String topic, byte[] payload) {
        Object command;
        try {
            command = avro.deserialize(topic, payload);
        } catch (RuntimeException e) {
            throw new PoisonMessageException("cannot decode message on " + topic + ": " + e.getMessage(), e);
        }
        return Optional.ofNullable(switch (command) {
            case ChargeCustomer c -> new Charge(c.getMetadata().getEventId(), c.getIdempotencyKey(), c.getBookingId(),
                    c.getCustomerId(), money(c.getAmount()), c.getPaymentMethodToken(),
                    c.getMetadata().getCorrelationId());
            case RefundPayment r -> new Refund(r.getMetadata().getEventId(), r.getIdempotencyKey(), r.getBookingId(),
                    r.getPaymentId(), money(r.getAmount()), r.getReason(), r.getMetadata().getCorrelationId());
            case null, default -> null;
        });
    }

    private static Money money(com.tourledger.events.common.Money m) {
        return Money.ofMinor(m.getAmountMinor(), m.getCurrency());
    }
}
