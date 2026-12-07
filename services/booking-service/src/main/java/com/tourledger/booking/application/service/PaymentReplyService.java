package com.tourledger.booking.application.service;

import com.tourledger.booking.application.port.in.HandlePaymentReplyUseCase;
import com.tourledger.booking.application.port.out.BookingRepository;
import com.tourledger.booking.application.port.out.SagaRepository;
import com.tourledger.booking.application.saga.SagaInstance;
import com.tourledger.booking.application.saga.SagaSettings;
import com.tourledger.booking.application.saga.SagaStartRequested;
import com.tourledger.booking.application.saga.SagaStatus;
import com.tourledger.booking.domain.model.Booking;
import com.tourledger.messaging.idempotency.ProcessedEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

/**
 * The saga's inbox for payment replies. ONE transaction per reply: idempotency marker + booking + saga. The saga is
 * then kicked off after commit, exactly like a new booking, and the poller is the safety net.
 *
 * <ul>
 *   <li>PaymentCaptured: CHARGING → CONFIRMING. If the saga is already compensating (not reachable by design, but
 *       cheap to handle), the capture is recorded so that compensation refunds it.</li>
 *   <li>PaymentFailed: a definitive decline → compensation (release every hold), reason PAYMENT_DECLINED.</li>
 *   <li>PaymentRefunded: the money is back; compensation can finish. A saga parked in NEEDS_ATTENTION while waiting
 *       for it is resumed, because the cause resolved itself.</li>
 * </ul>
 * A reply the booking cannot accept (e.g. a capture with a different payment id) throws a DomainRuleViolation:
 * that is a bug or data corruption, so the listener does not retry it but parks it in the dead-letter store.
 */
@Service
public class PaymentReplyService implements HandlePaymentReplyUseCase {

    private static final Logger log = LoggerFactory.getLogger(PaymentReplyService.class);

    /** Consumer name in processed_event. */
    public static final String CONSUMER = "booking-service";

    private final ProcessedEvents processedEvents;
    private final BookingRepository bookings;
    private final SagaRepository sagas;
    private final ApplicationEventPublisher events;
    private final SagaSettings settings;
    private final Clock clock;

    public PaymentReplyService(ProcessedEvents processedEvents, BookingRepository bookings, SagaRepository sagas,
                               ApplicationEventPublisher events, SagaSettings settings, Clock clock) {
        this.processedEvents = processedEvents;
        this.bookings = bookings;
        this.sagas = sagas;
        this.events = events;
        this.settings = settings;
        this.clock = clock;
    }

    @Override
    @Transactional
    public Outcome handle(PaymentReply reply) {
        if (!processedEvents.markProcessed(reply.eventId(), CONSUMER)) {
            return Outcome.DUPLICATE;
        }
        Booking booking = bookings.find(reply.bookingId())
                .orElseThrow(() -> new NotFoundException("booking " + reply.bookingId()));
        SagaInstance saga = sagas.findByBooking(reply.bookingId())
                .orElseThrow(() -> new NotFoundException("saga of booking " + reply.bookingId()));
        Instant now = clock.instant();

        switch (reply) {
            case PaymentReply.Captured captured -> {
                if (!booking.paymentCaptured(captured.paymentId())) {
                    return Outcome.DUPLICATE;
                }
                bookings.update(booking);
                if (saga.status() == SagaStatus.CHARGING) {
                    saga.advanceTo(SagaStatus.CONFIRMING, now, settings.lease());
                } else {
                    log.warn("saga {} is {} but payment {} was captured: compensation will refund it",
                            saga.sagaId(), saga.status(), captured.paymentId());
                    saga.leaseForRun(now, settings.lease());
                }
            }
            case PaymentReply.Declined declined -> {
                booking.paymentDeclined(declined.declineCode());
                bookings.update(booking);
                saga.startCompensation("PAYMENT_DECLINED", declined.declineCode(), now, settings.lease());
            }
            case PaymentReply.Refunded refunded -> {
                booking.paymentRefunded();
                bookings.update(booking);
                if (saga.status() == SagaStatus.NEEDS_ATTENTION) {
                    saga.resumeCompensation(now, settings.lease());
                } else {
                    saga.leaseForRun(now, settings.lease());
                }
            }
        }
        sagas.update(saga);   // optimistic: a concurrent runner makes this fail, and the listener retries the reply
        if (saga.status().isActive()) {
            events.publishEvent(new SagaStartRequested(saga.sagaId()));   // runs after commit
        }
        log.info("saga {}: applied {}", saga.sagaId(), reply.getClass().getSimpleName());
        return Outcome.APPLIED;
    }
}
