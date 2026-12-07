package com.tourledger.payment.adapter.out.outbox;

import com.tourledger.events.common.EventMetadata;
import com.tourledger.events.common.Money;
import com.tourledger.events.payment.PaymentCaptured;
import com.tourledger.events.payment.PaymentFailed;
import com.tourledger.events.payment.PaymentRefunded;
import com.tourledger.messaging.outbox.OutboxMessage;
import com.tourledger.messaging.outbox.OutboxWriter;
import com.tourledger.payment.application.port.out.PaymentEventPublisher;
import com.tourledger.payment.domain.model.Payment;
import com.tourledger.payment.domain.model.Refund;
import org.apache.avro.specific.SpecificRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Key = bookingId (the saga's ordering unit), correlationId = sagaId and causationId = the command's eventId, so a
 * trace runs from the booking request through the charge to the reply. occurredAt is the moment money moved
 * (capturedAt / refund completedAt): ledger books the journal entry on that date and reconciliation compares it with
 * the settlement report, which uses the same timestamps.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class OutboxPaymentEventPublisher implements PaymentEventPublisher {

    static final String AGGREGATE_TYPE = "Payment";
    static final String PRODUCER = "payment-service";

    private final OutboxWriter outbox;
    private final String topic;

    OutboxPaymentEventPublisher(OutboxWriter outbox, @Value("${tourledger.topics.payment-events}") String topic) {
        this.outbox = outbox;
        this.topic = topic;
    }

    @Override
    public void captured(Payment p) {
        UUID eventId = UUID.randomUUID();
        append(eventId, p.bookingId(), PaymentCaptured.newBuilder()
                .setMetadata(metadata(eventId, "PaymentCaptured", p.capturedAt().orElseThrow(), p.correlationId(),
                        p.causationId()))
                .setPaymentId(p.id())
                .setBookingId(p.bookingId())
                .setCustomerId(p.customerId())
                .setAmount(money(p.amount()))
                .setPspReference(p.pspReference().orElseThrow())
                .build());
    }

    @Override
    public void declined(Payment p) {
        UUID eventId = UUID.randomUUID();
        append(eventId, p.bookingId(), PaymentFailed.newBuilder()
                .setMetadata(metadata(eventId, "PaymentFailed", p.completedAt().orElseThrow(), p.correlationId(),
                        p.causationId()))
                .setBookingId(p.bookingId())
                .setCustomerId(p.customerId())
                .setAmount(money(p.amount()))
                .setDeclineCode(p.declineCode().orElseThrow())
                .build());
    }

    @Override
    public void refunded(Refund r, Payment p) {
        UUID eventId = UUID.randomUUID();
        append(eventId, r.bookingId(), PaymentRefunded.newBuilder()
                .setMetadata(metadata(eventId, "PaymentRefunded", r.completedAt().orElseThrow(), r.correlationId(),
                        r.causationId()))
                .setRefundId(r.id())
                .setPaymentId(p.id())
                .setBookingId(r.bookingId())
                .setAmount(money(r.amount()))
                .setPspReference(r.pspReference().orElseThrow())
                .build());
    }

    private void append(UUID eventId, UUID bookingId, SpecificRecord event) {
        outbox.append(new OutboxMessage(eventId, AGGREGATE_TYPE, bookingId.toString(), topic, event));
    }

    private static EventMetadata metadata(UUID eventId, String type, Instant occurredAt, String correlationId,
                                          String causationId) {
        return EventMetadata.newBuilder()
                .setEventId(eventId)
                .setEventType(type)
                .setOccurredAt(occurredAt)
                .setProducer(PRODUCER)
                .setCorrelationId(correlationId)
                .setCausationId(causationId)
                .build();
    }

    private static Money money(com.tourledger.kernel.money.Money m) {
        return Money.newBuilder().setAmountMinor(m.amountMinor()).setCurrency(m.currencyCode()).build();
    }
}
