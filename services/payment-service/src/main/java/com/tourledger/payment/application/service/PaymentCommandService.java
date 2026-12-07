package com.tourledger.payment.application.service;

import com.tourledger.payment.application.port.in.HandlePaymentCommandUseCase;
import com.tourledger.payment.application.port.out.PaymentRepository;
import com.tourledger.payment.application.port.out.RefundRepository;
import com.tourledger.payment.domain.model.IdempotencyKeyReuseException;
import com.tourledger.payment.domain.model.Payment;
import com.tourledger.payment.domain.model.PaymentRuleViolation;
import com.tourledger.payment.domain.model.PaymentStatus;
import com.tourledger.payment.domain.model.Refund;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

/**
 * Records charge/refund work. Deduplication is by the command's idempotency key (a business key), not by Kafka
 * eventId: a command re-sent by a retrying saga gets a NEW eventId but the SAME key, and must still be a no-op.
 * A duplicate does NOT re-publish the reply: the reply was written to the outbox with the state change, so it is
 * already guaranteed to arrive.
 */
@Service
@Transactional
class PaymentCommandService implements HandlePaymentCommandUseCase {

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final ProcessingSettings settings;

    PaymentCommandService(PaymentRepository payments, RefundRepository refunds, ApplicationEventPublisher events,
                          Clock clock, ProcessingSettings settings) {
        this.settings = settings;
        this.payments = payments;
        this.refunds = refunds;
        this.events = events;
        this.clock = clock;
    }

    @Override
    public Outcome handle(PaymentCommand command) {
        return switch (command) {
            case Charge c -> charge(c);
            case Refund r -> refund(r);
        };
    }

    private Outcome charge(Charge c) {
        String fingerprint = Payment.fingerprint(c.bookingId(), c.customerId(), c.amount(), c.paymentMethodToken());
        Optional<Payment> existing = payments.findByIdempotencyKey(c.idempotencyKey());
        if (existing.isPresent()) {
            return duplicateOrReuse(existing.get().sameRequestAs(fingerprint), c.idempotencyKey());
        }
        if (payments.findByBooking(c.bookingId()).stream().anyMatch(p -> p.status() != PaymentStatus.DECLINED)) {
            throw secondCharge(c);
        }
        Payment payment = Payment.request(UUID.randomUUID(), c.idempotencyKey(), c.bookingId(), c.customerId(),
                c.amount(), c.paymentMethodToken(), c.correlationId(), c.commandId().toString(),
                clock.instant().plus(settings.kickGrace()));
        try {
            payments.insert(payment);
        } catch (DuplicateKeyException e) {
            // A race the checks above could not see. Same key: rethrow, the retry finds the row (DUPLICATE).
            // Another key for the same booking: the one-live-charge index caught a second charge. Never charge it.
            if (String.valueOf(e.getMessage()).contains("payment_one_live_charge_per_booking")) {
                throw secondCharge(c);
            }
            throw e;
        }
        events.publishEvent(new PspWorkAccepted(PspWorkAccepted.Kind.PAYMENT, payment.id()));
        return Outcome.ACCEPTED;
    }

    private Outcome refund(Refund r) {
        Optional<com.tourledger.payment.domain.model.Refund> existing = refunds.findByIdempotencyKey(r.idempotencyKey());
        if (existing.isPresent()) {
            String fingerprint = com.tourledger.payment.domain.model.Refund.fingerprint(r.paymentId(), r.amount(),
                    r.reason());
            return duplicateOrReuse(existing.get().sameRequestAs(fingerprint), r.idempotencyKey());
        }
        Payment payment = payments.findById(r.paymentId())
                .orElseThrow(() -> new NotFoundException("payment " + r.paymentId() + " not found"));
        if (!payment.bookingId().equals(r.bookingId())) {
            throw new PaymentRuleViolation("payment " + payment.id() + " does not belong to booking " + r.bookingId());
        }
        var refund = com.tourledger.payment.domain.model.Refund.request(UUID.randomUUID(), r.idempotencyKey(), payment,
                r.amount(), r.reason(), r.correlationId(), r.commandId().toString(),
                clock.instant().plus(settings.kickGrace()));
        refunds.insert(refund);
        events.publishEvent(new PspWorkAccepted(PspWorkAccepted.Kind.REFUND, refund.id()));
        return Outcome.ACCEPTED;
    }

    private static PaymentRuleViolation secondCharge(Charge c) {
        return new PaymentRuleViolation("booking " + c.bookingId() + " already has a live charge; refusing a second "
                + "one under key '" + c.idempotencyKey() + "'");
    }

    private static Outcome duplicateOrReuse(boolean sameRequest, String key) {
        if (!sameRequest) {
            throw new IdempotencyKeyReuseException(key);
        }
        return Outcome.DUPLICATE;
    }
}
