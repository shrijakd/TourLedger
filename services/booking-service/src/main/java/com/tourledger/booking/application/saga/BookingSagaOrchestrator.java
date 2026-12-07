package com.tourledger.booking.application.saga;

import com.tourledger.booking.application.port.out.BookingEventPublisher;
import com.tourledger.booking.application.port.out.BookingRepository;
import com.tourledger.booking.application.port.out.PaymentCommandPublisher;
import com.tourledger.booking.application.port.out.SagaRepository;
import com.tourledger.booking.application.port.out.SupplierGateway;
import com.tourledger.booking.application.port.out.SupplierGateway.ConfirmOutcome;
import com.tourledger.booking.application.port.out.SupplierGateway.HoldOutcome;
import com.tourledger.booking.application.port.out.SupplierGateway.HoldRequest;
import com.tourledger.booking.application.port.out.SupplierGateway.ReleaseOutcome;
import com.tourledger.booking.domain.model.Booking;
import com.tourledger.booking.domain.model.BookingLine;
import com.tourledger.booking.domain.model.BookingStatus;
import com.tourledger.booking.domain.model.Ids.BookingId;
import com.tourledger.booking.domain.model.Ids.LineId;
import com.tourledger.booking.domain.model.LineStatus;
import com.tourledger.booking.domain.model.PaymentState;
import com.tourledger.observability.TracingExecutors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;

/**
 * Drives one booking saga: <b>hold every line → charge the customer → confirm every line → CONFIRMED</b>, or, if
 * that cannot happen, <b>refund the customer and release every line that may hold inventory → FAILED</b>.
 *
 * <h2>Step pattern: record intent → call → record outcome</h2>
 * Each step is split into short transactions with the remote calls OUTSIDE any transaction (no DB connection or
 * row lock is held while a slow supplier answers):
 * <ol>
 *   <li>TX 1: mark PENDING lines HOLD_REQUESTED (intent is durable before we call anyone);</li>
 *   <li>no TX: call all suppliers in parallel (virtual threads) with deterministic idempotency keys;</li>
 *   <li>TX 2: re-load the aggregate (optimistic version check) and apply every outcome at once.</li>
 * </ol>
 * A crash between 1 and 3 leaves lines HOLD_REQUESTED; the next run re-sends the same keys and the supplier
 * answers with the hold it already made.
 *
 * <h2>Outcomes</h2>
 * Definitive "no" → compensation. Unknown (timeout, 5xx, open circuit) → retry later with exponential backoff,
 * never treated as "no". Forward deadline passed → compensation. Compensation has no deadline (it must finish);
 * after {@code compensationMaxAttempts} attempts without progress the saga is parked in NEEDS_ATTENTION.
 *
 * <h2>Fencing</h2>
 * Every write uses the saga version read at the start of the step. If the lease was taken over meanwhile
 * (claiming bumps the version), the write fails and this runner steps back instead of overwriting the new owner.
 *
 * <h2>Payment (Phase 4, ADR-0014)</h2>
 * Charging is asynchronous: when every line is held, ONE transaction records CHARGE_REQUESTED, writes ChargeCustomer
 * to the outbox and moves the saga to CHARGING. The run ends there; payment-service's reply (PaymentCaptured /
 * PaymentFailed) is handled by {@code PaymentReplyService}, which moves the saga on and kicks it. CHARGING has no
 * deadline: the saga never walks away from a charge whose outcome it does not know.
 *
 * <h2>Customer cancellation (Phase 5)</h2>
 * A CONFIRMED booking's COMPLETED saga is reopened as CANCELLING with the quote fixed at request time. The run
 * refunds {@code customerRefund} (key {@code <sagaId>:cancel-refund}, skipped when the penalties eat everything),
 * releases every confirmed line with the line's original hold key, waits for PaymentRefunded, then marks the
 * booking CANCELLED and publishes BookingCancelled. No deadline: like compensation, it must finish.
 *
 * <h2>Events</h2>
 * BookingConfirmed / BookingFailed / BookingCancelled are written to the outbox in the same transaction as the status change.
 */
@Component
public class BookingSagaOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(BookingSagaOrchestrator.class);
    private static final int MAX_STEPS_PER_RUN = 10;

    private final SagaRepository sagas;
    private final BookingRepository bookings;
    private final SupplierGateway suppliers;
    private final BookingEventPublisher events;
    private final PaymentCommandPublisher paymentCommands;
    private final TransactionTemplate tx;
    private final SagaSettings settings;
    private final Clock clock;
    private final SagaTelemetry telemetry;

    public BookingSagaOrchestrator(SagaRepository sagas, BookingRepository bookings, SupplierGateway suppliers,
                                   BookingEventPublisher events, PaymentCommandPublisher paymentCommands,
                                   TransactionTemplate tx, SagaSettings settings, Clock clock,
                                   SagaTelemetry telemetry) {
        this.sagas = sagas;
        this.bookings = bookings;
        this.suppliers = suppliers;
        this.events = events;
        this.paymentCommands = paymentCommands;
        this.tx = tx;
        this.settings = settings;
        this.clock = clock;
        this.telemetry = telemetry;
    }

    /** Runs the saga until it finishes, parks (waiting for a retry) or needs a human. */
    public void run(UUID sagaId) {
        for (int step = 0; step < MAX_STEPS_PER_RUN; step++) {
            SagaInstance saga = loadSaga(sagaId);
            if (!saga.status().isActive()) {
                return;
            }
            if (saga.status().hasDeadline() && saga.deadlinePassed(clock.instant())) {
                inTx(() -> {
                    saga.startCompensation("SAGA_DEADLINE_EXCEEDED", saga.lastError(), clock.instant(), settings.lease());
                    sagas.update(saga);
                });
                log.warn("saga {} exceeded its deadline, compensating", sagaId);
                continue;
            }
            boolean progressed = telemetry.step(saga, () -> switch (saga.status()) {
                case STARTED -> begin(saga);
                case RESERVING -> reserve(saga);
                case CHARGING -> awaitPayment(saga);
                case CONFIRMING -> confirm(saga);
                case COMPENSATING -> compensate(saga);
                case CANCELLING -> cancel(saga);
                default -> false;
            });
            if (!progressed) {
                return;
            }
        }
    }

    private boolean begin(SagaInstance saga) {
        inTx(() -> {
            saga.advanceTo(SagaStatus.RESERVING, clock.instant(), settings.lease());
            sagas.update(saga);
        });
        return true;
    }

    // ------------------------------------------------------------------ step 1: hold every line

    private boolean reserve(SagaInstance saga) {
        // TX 1 - record intent
        Booking booking = inTx(() -> {
            Booking b = loadBooking(saga.bookingId());
            List<BookingLine> pending = b.linesIn(LineStatus.PENDING);
            if (pending.isEmpty()) {
                return b;
            }
            pending.forEach(l -> b.markHoldRequested(l.id()));
            bookings.update(b);
            return loadBooking(saga.bookingId());
        });

        // No TX - remote calls in parallel. HOLD_REQUESTED includes lines left over by a crashed run.
        Map<LineId, HoldOutcome> outcomes = callInParallel(booking.linesIn(LineStatus.HOLD_REQUESTED),
                line -> suppliers.hold(saga.holdKey(line.id()), HoldRequest.of(line)),
                HoldOutcome.Unknown::new);

        // TX 2 - record outcomes and decide
        return inTx(() -> {
            Instant now = clock.instant();
            Booking b = loadBooking(saga.bookingId());
            List<String> unknown = new ArrayList<>();
            outcomes.forEach((lineId, outcome) -> {
                if (b.findLine(lineId).map(l -> l.status() != LineStatus.HOLD_REQUESTED).orElse(true)) {
                    return; // already applied by a concurrent runner
                }
                switch (outcome) {
                    case HoldOutcome.Held held -> b.markHoldSucceeded(lineId, held.holdReference());
                    case HoldOutcome.Rejected rejected -> b.markHoldRejected(lineId, rejected.reason());
                    case HoldOutcome.Unknown u -> unknown.add(u.cause());
                }
            });
            boolean chargeNow = !b.anyLineRejected() && b.allLinesHeld();
            if (chargeNow) {
                b.requestCharge();      // same transaction and same (single) aggregate update as the hold outcomes
            }
            bookings.update(b);

            if (b.anyLineRejected()) {
                String reasons = b.linesIn(LineStatus.REJECTED).stream()
                        .map(l -> l.supplierId() + "=" + l.rejectionReason()).toList().toString();
                saga.startCompensation("SUPPLIER_REJECTED", reasons, now, settings.lease());
                sagas.update(saga);
                log.info("saga {}: hold rejected {}, compensating", saga.sagaId(), reasons);
                return true; // go straight on to compensation
            }
            if (chargeNow) {
                // intent + command + state change in ONE transaction: the charge can be neither lost nor duplicated
                paymentCommands.chargeCustomer(b, saga);
                saga.awaitPayment(now, settings.paymentReplyTimeout());
                sagas.update(saga);
                log.info("saga {}: every line held, charging {}", saga.sagaId(), b.totalSellPrice());
                return false; // the payment reply moves the saga on
            }
            retryLater(saga, now, unknown.size() + " hold outcome(s) unknown: " + unknown);
            return false;
        });
    }

    // ------------------------------------------------------------------ step 2: wait for the payment reply

    /**
     * The poller only gets here when the reply is late (it normally arrives first and moves the saga on). The
     * ChargeCustomer command is durable (outbox → Kafka) and so is the reply, so a late reply means payment-service
     * is down or slow: there is nothing to re-send and nothing to undo. Record it (visible in the API, alertable)
     * and keep waiting. Compensating here could refund nothing and then let a late capture keep the money.
     */
    private boolean awaitPayment(SagaInstance saga) {
        return inTx(() -> {
            Booking b = loadBooking(saga.bookingId());
            Instant now = clock.instant();
            saga.scheduleRetry(now, settings.paymentReplyTimeout(),
                    "no payment reply yet (payment " + b.payment() + ", check " + (saga.attempt() + 1) + ")");
            sagas.update(saga);
            log.warn("saga {}: still waiting for the payment reply ({})", saga.sagaId(), saga.lastError());
            return false;
        });
    }

    // ------------------------------------------------------------------ step 3: confirm every line

    private boolean confirm(SagaInstance saga) {
        Booking booking = inTx(() -> loadBooking(saga.bookingId()));

        Map<LineId, ConfirmOutcome> outcomes = callInParallel(booking.linesIn(LineStatus.HELD),
                line -> suppliers.confirm(saga.holdKey(line.id()), line.supplierType()),
                ConfirmOutcome.Unknown::new);

        return inTx(() -> {
            Instant now = clock.instant();
            Booking b = loadBooking(saga.bookingId());
            List<String> unknown = new ArrayList<>();
            List<String> refused = new ArrayList<>();
            outcomes.forEach((lineId, outcome) -> {
                if (b.findLine(lineId).map(l -> l.status() != LineStatus.HELD).orElse(true)) {
                    return;
                }
                switch (outcome) {
                    case ConfirmOutcome.Confirmed c -> b.markLineConfirmed(lineId, c.supplierReference());
                    case ConfirmOutcome.Refused r -> refused.add(lineId.value() + "=" + r.reason());
                    case ConfirmOutcome.Unknown u -> unknown.add(u.cause());
                }
            });

            if (!refused.isEmpty()) {
                bookings.update(b);
                saga.startCompensation("SUPPLIER_CONFIRM_REFUSED", refused.toString(), now, settings.lease());
                sagas.update(saga);
                log.info("saga {}: confirmation refused {}, compensating", saga.sagaId(), refused);
                return true;
            }
            if (b.allLinesConfirmed()) {
                b.confirm();                // the aggregate re-checks the invariant itself
                bookings.update(b);
                saga.complete(now);
                sagas.update(saga);
                telemetry.finished(saga, SagaTelemetry.Outcome.COMPLETED);
                events.bookingConfirmed(b, saga);
                log.info("saga {} completed: booking {} CONFIRMED", saga.sagaId(), b.id());
                return false;
            }
            bookings.update(b);
            retryLater(saga, now, unknown.size() + " confirm outcome(s) unknown: " + unknown);
            return false;
        });
    }

    // ------------------------------------------------------------------ compensation: refund + release

    /**
     * Gives back everything the saga took, in parallel:
     * <ul>
     *   <li><b>Money</b>: a CAPTURED payment gets a RefundPayment command (recorded as REFUND_REQUESTED in the same
     *       transaction); payment-service's PaymentRefunded reply completes it.</li>
     *   <li><b>Inventory</b>: every line that MAY hold supplier inventory is released: HELD, CONFIRMED and also
     *       HOLD_REQUESTED (its outcome is unknown, so the hold may exist; releasing an unknown key leaves a
     *       tombstone at the supplier, so a late hold request reserves nothing). REJECTED and PENDING hold nothing.</li>
     * </ul>
     * Only when no line may hold inventory AND no customer money is with us does the booking become FAILED and
     * BookingFailed get published (the aggregate enforces both).
     */
    private boolean compensate(SagaInstance saga) {
        Booking booking = inTx(() -> {
            Booking b = loadBooking(saga.bookingId());
            if (b.status() == BookingStatus.PENDING && b.payment() == PaymentState.CAPTURED) {
                b.requestRefund();
                bookings.update(b);
                paymentCommands.refundPayment(b, saga, saga.refundKey(), b.totalSellPrice(), saga.compensationReasonCode());
                log.info("saga {}: refund of {} requested", saga.sagaId(), b.totalSellPrice());
                return loadBooking(saga.bookingId());
            }
            return b;
        });
        if (booking.status() != BookingStatus.PENDING) {
            // Booking and saga change in ONE transaction, so this means manual intervention happened. Never guess.
            return inTx(() -> {
                saga.parkForAttention("booking is " + booking.status() + " while compensating", clock.instant());
                sagas.update(saga);
                telemetry.finished(saga, SagaTelemetry.Outcome.NEEDS_ATTENTION);
                return false;
            });
        }

        Map<LineId, ReleaseOutcome> outcomes = callInParallel(booking.linesRequiringCompensation(),
                line -> suppliers.release(saga.holdKey(line.id()), line.supplierType()),
                ReleaseOutcome.Unknown::new);

        return inTx(() -> {
            Instant now = clock.instant();
            Booking b = loadBooking(saga.bookingId());
            List<String> unknown = new ArrayList<>();
            outcomes.forEach((lineId, outcome) -> {
                boolean stillHolding = b.findLine(lineId).map(l -> l.status().mayHoldSupplierInventory()).orElse(false);
                if (!stillHolding) {
                    return;
                }
                switch (outcome) {
                    case ReleaseOutcome.Released r -> b.markLineReleased(lineId);
                    case ReleaseOutcome.Unknown u -> unknown.add(u.cause());
                }
            });

            if (b.linesRequiringCompensation().isEmpty() && b.payment().mayHoldCustomerMoney()) {
                // Inventory is back; the money is on its way back. The reply wakes the saga up; this is only the
                // fallback poll. Not counted towards NEEDS_ATTENTION: payment-service alerts on its own unresolved
                // refunds, and parking here would hide a refund that is merely slow.
                bookings.update(b);
                saga.scheduleRetry(now, settings.paymentReplyTimeout(), "waiting for payment " + b.payment());
                sagas.update(saga);
                return false;
            }
            if (b.linesRequiringCompensation().isEmpty()) {
                b.fail(saga.compensationReason());   // the aggregate refuses if anything is still held
                bookings.update(b);
                saga.compensated(now);
                sagas.update(saga);
                telemetry.finished(saga, SagaTelemetry.Outcome.COMPENSATED);
                events.bookingFailed(b, saga);
                log.info("saga {} compensated: booking {} FAILED ({})", saga.sagaId(), b.id(), saga.compensationReasonCode());
                return false;
            }

            bookings.update(b);
            String error = "compensation incomplete, " + unknown.size() + " release outcome(s) unknown: " + unknown;
            if (saga.attempt() + 1 >= settings.compensationMaxAttempts()) {
                saga.parkForAttention(error, now);
                sagas.update(saga);
                telemetry.finished(saga, SagaTelemetry.Outcome.NEEDS_ATTENTION);
                log.error("saga {} NEEDS_ATTENTION after {} compensation attempts: {}", saga.sagaId(),
                        settings.compensationMaxAttempts(), error);
                return false;
            }
            retryLater(saga, now, error);
            return false;
        });
    }

    // ------------------------------------------------------------------ customer cancellation: refund + release

    /**
     * Same shape as {@link #compensate}: request the refund (intent + command in one transaction), release the lines
     * outside any transaction, record the outcomes. The booking is CANCELLED only when no line holds inventory and
     * the money is settled (the aggregate and a DB constraint both check it).
     */
    private boolean cancel(SagaInstance saga) {
        Booking booking = inTx(() -> {
            Booking b = loadBooking(saga.bookingId());
            if (b.cancellationRefundDue()) {
                b.requestRefund();
                bookings.update(b);
                paymentCommands.refundPayment(b, saga, saga.cancellationRefundKey(),
                        b.cancellation().orElseThrow().customerRefund(), SagaInstance.CANCELLATION_REASON);
                log.info("saga {}: cancellation refund of {} requested", saga.sagaId(),
                        b.cancellation().orElseThrow().customerRefund());
                return loadBooking(saga.bookingId());
            }
            return b;
        });
        if (booking.status() != BookingStatus.CANCELLING) {
            return inTx(() -> {
                saga.parkForAttention("booking is " + booking.status() + " while cancelling", clock.instant());
                sagas.update(saga);
                telemetry.finished(saga, SagaTelemetry.Outcome.NEEDS_ATTENTION);
                return false;
            });
        }

        Map<LineId, ReleaseOutcome> outcomes = callInParallel(booking.linesRequiringCompensation(),
                line -> suppliers.release(saga.holdKey(line.id()), line.supplierType()),
                ReleaseOutcome.Unknown::new);

        return inTx(() -> {
            Instant now = clock.instant();
            Booking b = loadBooking(saga.bookingId());
            List<String> unknown = new ArrayList<>();
            outcomes.forEach((lineId, outcome) -> {
                boolean stillHolding = b.findLine(lineId).map(l -> l.status().mayHoldSupplierInventory()).orElse(false);
                if (!stillHolding) {
                    return;
                }
                switch (outcome) {
                    case ReleaseOutcome.Released r -> b.markLineReleased(lineId);
                    case ReleaseOutcome.Unknown u -> unknown.add(u.cause());
                }
            });

            if (b.linesRequiringCompensation().isEmpty() && b.payment() == PaymentState.REFUND_REQUESTED) {
                bookings.update(b);
                saga.scheduleRetry(now, settings.paymentReplyTimeout(), "waiting for the cancellation refund");
                sagas.update(saga);
                return false;   // PaymentRefunded wakes the saga up
            }
            if (b.linesRequiringCompensation().isEmpty()) {
                b.completeCancellation();
                bookings.update(b);
                saga.cancelled(now);
                sagas.update(saga);
                telemetry.finished(saga, SagaTelemetry.Outcome.CANCELLED);
                events.bookingCancelled(b, saga);
                log.info("saga {}: booking {} CANCELLED, refunded {}", saga.sagaId(), b.id(),
                        b.cancellation().orElseThrow().customerRefund());
                return false;
            }

            bookings.update(b);
            String error = "cancellation incomplete, " + unknown.size() + " release outcome(s) unknown: " + unknown;
            if (saga.attempt() + 1 >= settings.compensationMaxAttempts()) {
                saga.parkForAttention(error, now);
                sagas.update(saga);
                telemetry.finished(saga, SagaTelemetry.Outcome.NEEDS_ATTENTION);
                log.error("saga {} NEEDS_ATTENTION after {} cancellation attempts: {}", saga.sagaId(),
                        settings.compensationMaxAttempts(), error);
                return false;
            }
            retryLater(saga, now, error);
            return false;
        });
    }

    // ------------------------------------------------------------------ helpers

    private void retryLater(SagaInstance saga, Instant now, String error) {
        saga.scheduleRetry(now, settings.backoff(saga.attempt(), ThreadLocalRandom.current().nextDouble()), error);
        sagas.update(saga);
        log.info("saga {} will retry (attempt {}): {}", saga.sagaId(), saga.attempt(), error);
    }

    /**
     * Fans out one call per line on virtual threads. Any unexpected exception becomes an "unknown" outcome:
     * when in doubt, the saga retries with the same key rather than assuming failure. The pool carries the step's
     * trace context, so every supplier call is a child span of the step (ADR-0019).
     */
    private <T> Map<LineId, T> callInParallel(List<BookingLine> lines, Function<BookingLine, T> call,
                                              Function<String, T> unknown) {
        Map<LineId, T> results = new LinkedHashMap<>();
        if (lines.isEmpty()) {
            return results;
        }
        try (ExecutorService pool = TracingExecutors.propagating(Executors.newVirtualThreadPerTaskExecutor())) {
            Map<LineId, Future<T>> futures = new LinkedHashMap<>();
            lines.forEach(line -> futures.put(line.id(), pool.submit(() -> call.apply(line))));
            futures.forEach((lineId, future) -> {
                try {
                    results.put(lineId, future.get());
                } catch (ExecutionException e) {
                    results.put(lineId, unknown.apply(String.valueOf(e.getCause())));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    results.put(lineId, unknown.apply("interrupted"));
                }
            });
        }
        return results;
    }

    private SagaInstance loadSaga(UUID sagaId) {
        return sagas.find(sagaId).orElseThrow(() -> new IllegalStateException("no saga " + sagaId));
    }

    private Booking loadBooking(BookingId id) {
        return bookings.find(id).orElseThrow(() -> new IllegalStateException("no booking " + id));
    }

    private <T> T inTx(java.util.function.Supplier<T> work) {
        return tx.execute(status -> work.get());
    }

    private void inTx(Runnable work) {
        tx.executeWithoutResult(status -> work.run());
    }
}
