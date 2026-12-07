package com.tourledger.booking.adapter.out.outbox;

import com.tourledger.booking.application.port.out.PaymentCommandPublisher;
import com.tourledger.booking.application.saga.SagaInstance;
import com.tourledger.booking.domain.model.Booking;
import com.tourledger.commands.payment.ChargeCustomer;
import com.tourledger.commands.payment.RefundPayment;
import com.tourledger.messaging.outbox.OutboxMessage;
import com.tourledger.messaging.outbox.OutboxWriter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

import static com.tourledger.booking.adapter.out.outbox.OutboxBookingEventPublisher.metadata;
import static com.tourledger.booking.adapter.out.outbox.OutboxBookingEventPublisher.money;

/**
 * Commands to payment-service go through the same outbox as events (ADR-0007): the charge instruction is committed
 * atomically with {@code CHARGE_REQUESTED}, so it can neither be lost (crash after commit) nor sent for a state
 * change that rolled back. Topic {@code tourledger.payment.commands}, key = bookingId.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class OutboxPaymentCommandPublisher implements PaymentCommandPublisher {

    private final OutboxWriter outbox;
    private final String topic;
    private final Clock clock;

    OutboxPaymentCommandPublisher(OutboxWriter outbox, @Value("${tourledger.topics.payment-commands}") String topic,
                                  Clock clock) {
        this.outbox = outbox;
        this.topic = topic;
        this.clock = clock;
    }

    @Override
    public void chargeCustomer(Booking b, SagaInstance saga) {
        UUID eventId = UUID.randomUUID();
        append(eventId, b, ChargeCustomer.newBuilder()
                .setMetadata(metadata(eventId, "ChargeCustomer", saga, clock))
                .setIdempotencyKey(saga.chargeKey())
                .setBookingId(b.id().value())
                .setCustomerId(b.customerId().value())
                .setAmount(money(b.totalSellPrice()))
                .setPaymentMethodToken(b.paymentMethodToken())
                .build());
    }

    @Override
    public void refundPayment(Booking b, SagaInstance saga, String idempotencyKey,
                              com.tourledger.kernel.money.Money amount, String reason) {
        UUID paymentId = b.paymentId().orElseThrow(() ->
                new IllegalStateException("booking " + b.id() + " has no captured payment to refund"));
        UUID eventId = UUID.randomUUID();
        append(eventId, b, RefundPayment.newBuilder()
                .setMetadata(metadata(eventId, "RefundPayment", saga, clock))
                .setIdempotencyKey(idempotencyKey)
                .setBookingId(b.id().value())
                .setPaymentId(paymentId)
                .setAmount(money(amount))
                .setReason(reason)
                .build());
    }

    private void append(UUID eventId, Booking b, org.apache.avro.specific.SpecificRecord command) {
        outbox.append(new OutboxMessage(eventId, OutboxBookingEventPublisher.AGGREGATE_TYPE,
                b.id().value().toString(), topic, command));
    }
}
