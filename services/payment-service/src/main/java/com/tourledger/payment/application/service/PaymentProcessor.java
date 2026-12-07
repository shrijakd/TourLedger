package com.tourledger.payment.application.service;

import com.tourledger.payment.application.port.in.ProcessPaymentsUseCase;
import com.tourledger.payment.application.port.out.PaymentEventPublisher;
import com.tourledger.payment.application.port.out.PaymentProvider;
import com.tourledger.payment.application.port.out.PaymentProvider.ChargeInstruction;
import com.tourledger.payment.application.port.out.PaymentProvider.ChargeResult;
import com.tourledger.payment.application.port.out.PaymentProvider.RefundInstruction;
import com.tourledger.payment.application.port.out.PaymentProvider.RefundResult;
import com.tourledger.payment.application.port.out.PaymentProviderException;
import com.tourledger.payment.application.port.out.PaymentRepository;
import com.tourledger.payment.application.port.out.RefundRepository;
import com.tourledger.payment.domain.model.Payment;
import com.tourledger.payment.domain.model.PaymentStatus;
import com.tourledger.payment.domain.model.Refund;
import com.tourledger.payment.domain.model.RefundStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

/**
 * Intent → call → outcome, the same shape as the booking saga's supplier steps (ADR-0006):
 * <pre>
 * TX1  lease the PENDING row (attempts + 1)                       short, no I/O
 * ---  attempt 1: charge(key)                                     NO transaction, NO connection held
 *      attempt 2+: findCharge(key) first; charge(key) only if the PSP has never seen the key
 * TX2  outcome + reply event (outbox), guarded by version         short, no I/O
 * </pre>
 * An exception from the PSP is an UNKNOWN outcome: the row stays PENDING with a backoff, and the next attempt
 * starts with a status lookup. The processor never turns "I don't know" into DECLINED: declining a charge that
 * actually went through is how customers pay for a trip they do not get.
 */
@Service
class PaymentProcessor implements ProcessPaymentsUseCase {

    private static final Logger log = LoggerFactory.getLogger(PaymentProcessor.class);

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final PaymentProvider psp;
    private final PaymentEventPublisher events;
    private final ProcessingSettings settings;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final PaymentTelemetry telemetry;

    PaymentProcessor(PaymentRepository payments, RefundRepository refunds, PaymentProvider psp,
                     PaymentEventPublisher events, ProcessingSettings settings, PlatformTransactionManager txManager,
                     Clock clock, PaymentTelemetry telemetry) {
        this.telemetry = telemetry;
        this.payments = payments;
        this.refunds = refunds;
        this.psp = psp;
        this.events = events;
        this.settings = settings;
        this.tx = new TransactionTemplate(txManager);
        this.clock = clock;
    }

    @Override
    public void processPayment(UUID paymentId) {
        Optional<Payment> leased = tx.execute(s -> payments.claim(paymentId, clock.instant(), settings.lease()));
        if (leased == null || leased.isEmpty()) {
            return;   // final, not due, or another processor holds the lease
        }
        Payment payment = leased.get();
        ChargeResult result;
        try {
            result = askOrCharge(payment);
        } catch (PaymentProviderException e) {
            log.warn("payment {} attempt {}: outcome unknown ({}), will look it up", paymentId, payment.attempts(),
                    e.getMessage());
            onPayment(paymentId, p -> p.outcomeUnknown(e.getMessage(),
                    clock.instant().plus(settings.backoff(p.attempts()))));
            return;
        }
        onPayment(paymentId, p -> {
            switch (result) {
                case ChargeResult.Captured c -> {
                    p.captured(c.pspReference(), clock.instant());
                    events.captured(p);
                }
                case ChargeResult.Declined d -> {
                    p.declined(d.declineCode(), clock.instant());
                    events.declined(p);
                }
            }
        });
    }

    private ChargeResult askOrCharge(Payment p) {
        if (p.attempts() > 1) {
            Optional<ChargeResult> known = telemetry.pspCall("find_charge", p.idempotencyKey(),
                    () -> psp.findCharge(p.idempotencyKey()),
                    r -> r.map(PaymentTelemetry::outcomeOf).orElse("not_found"));
            if (known.isPresent()) {
                log.info("payment {}: PSP already had key {}, recovered result {}", p.id(), p.idempotencyKey(),
                        known.get());
                return known.get();
            }
        }
        return telemetry.pspCall("charge", p.idempotencyKey(),
                () -> psp.charge(new ChargeInstruction(p.idempotencyKey(), p.amount(), p.paymentMethodToken())),
                PaymentTelemetry::outcomeOf);
    }

    @Override
    public void processRefund(UUID refundId) {
        Optional<Refund> leased = tx.execute(s -> refunds.claim(refundId, clock.instant(), settings.lease()));
        if (leased == null || leased.isEmpty()) {
            return;
        }
        Refund refund = leased.get();
        RefundResult result;
        try {
            result = askOrRefund(refund);
        } catch (PaymentProviderException e) {
            log.warn("refund {} attempt {}: outcome unknown ({}), will look it up", refundId, refund.attempts(),
                    e.getMessage());
            onRefund(refundId, (r, p) -> r.outcomeUnknown(e.getMessage(),
                    clock.instant().plus(settings.backoff(r.attempts()))));
            return;
        }
        onRefund(refundId, (r, p) -> {
            r.succeeded(result.pspReference(), clock.instant());
            if (r.refundsAllOf(p)) {
                p.refunded(clock.instant());
                payments.update(p);
            }
            events.refunded(r, p);
        });
    }

    private RefundResult askOrRefund(Refund r) {
        if (r.attempts() > 1) {
            Optional<RefundResult> known = telemetry.pspCall("find_refund", r.idempotencyKey(),
                    () -> psp.findRefund(r.idempotencyKey()), found -> found.isPresent() ? "refunded" : "not_found");
            if (known.isPresent()) {
                return known.get();
            }
        }
        String chargeReference = payments.findById(r.paymentId()).flatMap(Payment::pspReference)
                .orElseThrow(() -> new IllegalStateException("refund " + r.id() + " of an uncaptured payment"));
        return telemetry.pspCall("refund", r.idempotencyKey(),
                () -> psp.refund(new RefundInstruction(r.idempotencyKey(), chargeReference, r.amount())),
                result -> "refunded");
    }

    @Override
    public int processDue() {
        int processed = 0;
        for (UUID id : payments.findDue(clock.instant(), settings.pollBatch())) {
            processPayment(id);
            processed++;
        }
        for (UUID id : refunds.findDue(clock.instant(), settings.pollBatch())) {
            processRefund(id);
            processed++;
        }
        return processed;
    }

    private void onPayment(UUID id, java.util.function.Consumer<Payment> change) {
        try {
            tx.executeWithoutResult(s -> {
                Payment fresh = payments.findById(id).orElseThrow();
                if (fresh.status() != PaymentStatus.PENDING) {
                    return;   // another processor (lease expired mid-call) already recorded the outcome
                }
                change.accept(fresh);
                payments.update(fresh);
            });
        } catch (OptimisticLockingFailureException e) {
            log.info("payment {} changed concurrently, the other writer's outcome stands", id);
        }
    }

    private void onRefund(UUID id, java.util.function.BiConsumer<Refund, Payment> change) {
        try {
            tx.executeWithoutResult(s -> {
                Refund fresh = refunds.findById(id).orElseThrow();
                if (fresh.status() != RefundStatus.PENDING) {
                    return;
                }
                Payment payment = payments.findById(fresh.paymentId()).orElseThrow();
                change.accept(fresh, payment);
                refunds.update(fresh);
            });
        } catch (OptimisticLockingFailureException e) {
            log.info("refund {} changed concurrently, the other writer's outcome stands", id);
        }
    }
}
