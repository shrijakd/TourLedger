package com.tourledger.booking.adapter.out.outbox;

import com.tourledger.booking.application.port.out.BookingEventPublisher;
import com.tourledger.booking.application.saga.SagaInstance;
import com.tourledger.booking.domain.model.Booking;
import com.tourledger.booking.domain.model.BookingLine;
import com.tourledger.booking.domain.model.Cancellation;
import com.tourledger.booking.domain.model.PaymentState;
import com.tourledger.booking.domain.model.WorkingCalendarProvider;
import com.tourledger.events.booking.BookingCancelled;
import com.tourledger.events.booking.BookingConfirmed;
import com.tourledger.events.booking.CancelledLine;
import com.tourledger.events.booking.BookingFailed;
import com.tourledger.events.booking.BookingRequested;
import com.tourledger.events.common.EventMetadata;
import com.tourledger.events.common.Money;
import com.tourledger.events.common.SupplierType;
import com.tourledger.messaging.outbox.OutboxMessage;
import com.tourledger.messaging.outbox.OutboxWriter;
import org.apache.avro.specific.SpecificRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

/**
 * Transactional outbox (ADR-0002): maps domain state to Avro events and appends them to {@code outbox} within the
 * caller's transaction. Debezium publishes committed rows to Kafka; a rolled-back transaction leaves no event.
 *
 * <p>{@code Propagation.MANDATORY}: calling this outside a transaction is a bug (the event could exist without its
 * state change, or vice versa), so it fails loudly instead of silently opening a transaction of its own.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class OutboxBookingEventPublisher implements BookingEventPublisher {

    static final String PRODUCER = "booking-service";
    static final String AGGREGATE_TYPE = "Booking";

    private final OutboxWriter outbox;
    private final WorkingCalendarProvider calendars;
    private final String topic;
    private final Clock clock;

    OutboxBookingEventPublisher(OutboxWriter outbox, WorkingCalendarProvider calendars,
                                @Value("${tourledger.topics.booking-events}") String topic, Clock clock) {
        this.outbox = outbox;
        this.calendars = calendars;
        this.topic = topic;
        this.clock = clock;
    }

    @Override
    public void bookingRequested(Booking b, SagaInstance saga) {
        UUID eventId = UUID.randomUUID();
        append(eventId, b, BookingRequested.newBuilder()
                .setMetadata(metadata(eventId, "BookingRequested", saga, clock))
                .setBookingId(b.id().value())
                .setTourId(b.tourId().value())
                .setCustomerId(b.customerId().value())
                .setLines(lines(b))
                .setTotalSellPrice(money(b.totalSellPrice()))
                .build());
    }

    @Override
    public void bookingConfirmed(Booking b, SagaInstance saga) {
        UUID eventId = UUID.randomUUID();
        append(eventId, b, BookingConfirmed.newBuilder()
                .setMetadata(metadata(eventId, "BookingConfirmed", saga, clock))
                .setBookingId(b.id().value())
                .setTourId(b.tourId().value())
                .setCustomerId(b.customerId().value())
                .setPaymentId(b.paymentId().orElse(null))
                .setLines(lines(b))
                .setTotalSellPrice(money(b.totalSellPrice()))
                .setTotalCost(money(b.totalCost()))
                .build());
    }

    @Override
    public void bookingFailed(Booking b, SagaInstance saga) {
        UUID eventId = UUID.randomUUID();
        append(eventId, b, BookingFailed.newBuilder()
                .setMetadata(metadata(eventId, "BookingFailed", saga, clock))
                .setBookingId(b.id().value())
                .setCustomerId(b.customerId().value())
                .setReasonCode(saga.compensationReasonCode())
                .setReason(b.failureReason().orElse(saga.compensationReasonCode()))
                .setRefundedAmount(b.payment() == PaymentState.REFUNDED ? money(b.totalSellPrice()) : null)
                .build());
    }

    @Override
    public void bookingCancelled(Booking b, SagaInstance saga) {
        Cancellation c = b.cancellation().orElseThrow(() ->
                new IllegalStateException("booking " + b.id() + " has no cancellation"));
        UUID eventId = UUID.randomUUID();
        append(eventId, b, BookingCancelled.newBuilder()
                .setMetadata(metadata(eventId, "BookingCancelled", saga, clock))
                .setBookingId(b.id().value())
                .setCustomerId(b.customerId().value())
                .setReason(c.reason())
                .setSupplierPenalty(money(c.quote().supplierPenalty()))
                .setCustomerRefund(money(c.customerRefund()))
                .setCancellationDate(c.quote().cancellationDate())
                .setLines(b.lines().stream().map(l -> CancelledLine.newBuilder()
                        .setLineId(l.id().value())
                        .setSupplierId(l.supplierId())
                        .setCost(money(l.cost()))
                        .setPenalty(money(c.penaltyFor(l.id())))
                        .build()).toList())
                .build());
    }

    private void append(UUID eventId, Booking b, SpecificRecord event) {
        // key = bookingId: every event of one booking lands in one partition, in commit order
        outbox.append(new OutboxMessage(eventId, AGGREGATE_TYPE, b.id().value().toString(), topic, event));
    }

    static EventMetadata metadata(UUID eventId, String eventType, SagaInstance saga, Clock clock) {
        return EventMetadata.newBuilder()
                .setEventId(eventId)
                .setEventType(eventType)
                .setOccurredAt(clock.instant())
                .setProducer(PRODUCER)
                .setCorrelationId(saga.sagaId().toString())
                .setCausationId(null)
                .build();
    }

    private List<com.tourledger.events.common.BookingLine> lines(Booking b) {
        return b.lines().stream().map(this::line).toList();
    }

    private com.tourledger.events.common.BookingLine line(BookingLine l) {
        return com.tourledger.events.common.BookingLine.newBuilder()
                .setLineId(l.id().value())
                .setSegmentId(l.segmentId().value())
                .setSupplierType(SupplierType.valueOf(l.supplierType().name()))
                .setSupplierId(l.supplierId())
                .setProductCode(l.productCode())
                .setServiceDate(l.serviceDate())
                .setQuantity(l.quantity())
                .setCost(money(l.cost()))
                .setSellPrice(money(l.sellPrice()))
                .setSupplierReference(l.supplierReference())
                .setCancellationDeadline(l.cancellationPolicy()
                        .deadline(l.serviceDate(), calendars.forCountry(l.supplierCountry())))
                .setSupplierCountry(l.supplierCountry())
                .build();
    }

    static Money money(com.tourledger.kernel.money.Money m) {
        return Money.newBuilder().setAmountMinor(m.amountMinor()).setCurrency(m.currencyCode()).build();
    }
}
