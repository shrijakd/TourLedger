package com.tourledger.booking.application.saga;

import com.tourledger.booking.domain.model.Ids.BookingId;
import com.tourledger.booking.domain.model.Ids.LineId;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Persisted state of one booking saga.
 *
 * <p>{@code nextAttemptAt} doubles as a <b>lease</b>: while it lies in the future, no poller picks the saga up.
 * A runner that crashes simply lets its lease expire, and another instance resumes the saga from its persisted
 * state. Every step is safe to repeat because supplier calls use deterministic keys ({@link #holdKey}).
 *
 * <p>{@code compensationReason} is kept apart from {@code lastError}: retries overwrite the last error, but the
 * reason the booking failed must survive until it is written to the booking and the BookingFailed event.
 */
public final class SagaInstance {

    /** Reason code of a customer cancellation (first token of {@code compensationReason}). */
    public static final String CANCELLATION_REASON = "CUSTOMER_CANCELLATION";

    private final UUID sagaId;
    private final BookingId bookingId;
    private SagaStatus status;
    private int attempt;
    private Instant nextAttemptAt;
    private final Instant deadlineAt;
    private String lastError;
    private String compensationReason;
    private final long version;
    private final Instant startedAt;

    public SagaInstance(UUID sagaId, BookingId bookingId, SagaStatus status, int attempt, Instant nextAttemptAt,
                        Instant deadlineAt, String lastError, String compensationReason, long version,
                        Instant startedAt) {
        this.sagaId = Objects.requireNonNull(sagaId);
        this.bookingId = Objects.requireNonNull(bookingId);
        this.status = Objects.requireNonNull(status);
        this.attempt = attempt;
        this.nextAttemptAt = Objects.requireNonNull(nextAttemptAt);
        this.deadlineAt = Objects.requireNonNull(deadlineAt);
        this.lastError = lastError;
        this.compensationReason = compensationReason;
        this.version = version;
        this.startedAt = Objects.requireNonNull(startedAt);
    }

    /** New saga, leased to the creator for {@code lease} so the poller does not race the immediate kick-off. */
    public static SagaInstance start(BookingId bookingId, Instant now, Duration lease, Duration timeout) {
        return new SagaInstance(UUID.randomUUID(), bookingId, SagaStatus.STARTED, 0, now.plus(lease),
                now.plus(timeout), null, null, 0, now);
    }

    /**
     * Deterministic idempotency key for everything this saga does with one line at its supplier.
     * Re-running a step after a crash or timeout sends the same key, so the supplier returns the same hold.
     */
    public String holdKey(LineId lineId) {
        return sagaId + ":" + lineId.value();
    }

    /** Idempotency key of the charge: however often ChargeCustomer is delivered, the customer is charged once. */
    public String chargeKey() {
        return sagaId + ":charge";
    }

    /** Idempotency key of the compensating refund. */
    public String refundKey() {
        return sagaId + ":refund";
    }

    /** Idempotency key of the (partial) refund of a customer cancellation: a different money movement. */
    public String cancellationRefundKey() {
        return sagaId + ":cancel-refund";
    }

    /**
     * ChargeCustomer is on its way: wait for payment-service's reply. The reply listener moves the saga on; until
     * then a poll after {@code replyTimeout} only notes that the answer is late (CHARGING has no deadline).
     */
    public void awaitPayment(Instant now, Duration replyTimeout) {
        this.status = SagaStatus.CHARGING;
        this.attempt = 0;
        this.lastError = null;
        this.nextAttemptAt = now.plus(replyTimeout);
    }

    /**
     * A payment reply moved the saga on: lease it to the after-commit kick-off, exactly like a new saga. If that
     * instance dies, the poller resumes the saga once the lease expires.
     */
    public void leaseForRun(Instant now, Duration lease) {
        this.nextAttemptAt = now.plus(lease);
    }

    /** Progress was made: move on, reset the failure counter, keep the lease. */
    public void advanceTo(SagaStatus next, Instant now, Duration lease) {
        this.status = next;
        this.attempt = 0;
        this.lastError = null;
        this.nextAttemptAt = now.plus(lease);
    }

    /** No progress (outcomes unknown): release the lease until {@code now + backoff}. */
    public void scheduleRetry(Instant now, Duration backoff, String error) {
        this.attempt++;
        this.lastError = error;
        this.nextAttemptAt = now.plus(backoff);
    }

    /**
     * Forward path is over: every side effect must be undone. The current runner goes on to compensate right away
     * and KEEPS the lease: making the saga due "now" would let the poller claim it mid-run, which fences off this
     * runner (version bump) and stalls the saga until the new lease expires.
     *
     * @param reasonCode machine-readable cause, e.g. SUPPLIER_REJECTED (first token of the stored reason)
     */
    public void startCompensation(String reasonCode, String detail, Instant now, Duration lease) {
        if (status == SagaStatus.COMPENSATING) {
            return;
        }
        this.status = SagaStatus.COMPENSATING;
        this.attempt = 0;
        this.compensationReason = detail == null || detail.isBlank() ? reasonCode : reasonCode + " " + detail;
        this.lastError = compensationReason;
        this.nextAttemptAt = now.plus(lease);
    }

    /** Compensation could not make progress {@code maxAttempts} times: stop retrying and alert a human. */
    public void parkForAttention(String error, Instant now) {
        this.status = SagaStatus.NEEDS_ATTENTION;
        this.lastError = error;
        this.nextAttemptAt = now;
    }

    /**
     * Operator fixed the cause (supplier back online, data corrected): try again. A parked cancellation goes back to
     * CANCELLING, anything else to COMPENSATING. Leased to the after-commit kick-off; if that instance dies, the
     * poller resumes it once the lease expires.
     */
    public void resumeCompensation(Instant now, Duration lease) {
        if (status != SagaStatus.NEEDS_ATTENTION) {
            throw new IllegalStateException("saga " + sagaId + " is " + status + ", only NEEDS_ATTENTION can be resumed");
        }
        this.status = isCancellation() ? SagaStatus.CANCELLING : SagaStatus.COMPENSATING;
        this.attempt = 0;
        this.nextAttemptAt = now.plus(lease);
    }

    /**
     * Phase 5: the customer cancelled the confirmed booking. The SAME saga instance (one per booking) is reopened, so
     * its keys stay stable: releasing a line reuses the line's hold key, which the supplier knows.
     */
    public void startCancellation(String reason, Instant now, Duration lease) {
        if (status != SagaStatus.COMPLETED) {
            throw new IllegalStateException("saga " + sagaId + " is " + status + ", only COMPLETED can be cancelled");
        }
        this.status = SagaStatus.CANCELLING;
        this.attempt = 0;
        this.compensationReason = CANCELLATION_REASON + " " + reason;
        this.lastError = null;
        this.nextAttemptAt = now.plus(lease);
    }

    public void cancelled(Instant now) {
        this.status = SagaStatus.CANCELLED;
        this.lastError = null;
        this.nextAttemptAt = now;
    }

    /** True if this saga is undoing a customer cancellation (not a failed booking). */
    public boolean isCancellation() {
        return CANCELLATION_REASON.equals(compensationReasonCode());
    }

    public void compensated(Instant now) {
        this.status = SagaStatus.COMPENSATED;
        this.lastError = null;
        this.nextAttemptAt = now;
    }

    public void complete(Instant now) {
        this.status = SagaStatus.COMPLETED;
        this.lastError = null;
        this.nextAttemptAt = now;
    }

    public boolean deadlinePassed(Instant now) {
        return !now.isBefore(deadlineAt);
    }

    /** Machine-readable failure code, e.g. SUPPLIER_REJECTED. */
    public String compensationReasonCode() {
        if (compensationReason == null) {
            return "UNKNOWN";
        }
        int space = compensationReason.indexOf(' ');
        return space < 0 ? compensationReason : compensationReason.substring(0, space);
    }

    public UUID sagaId() {
        return sagaId;
    }

    public BookingId bookingId() {
        return bookingId;
    }

    public SagaStatus status() {
        return status;
    }

    public int attempt() {
        return attempt;
    }

    public Instant nextAttemptAt() {
        return nextAttemptAt;
    }

    public Instant deadlineAt() {
        return deadlineAt;
    }

    public String lastError() {
        return lastError;
    }

    public String compensationReason() {
        return compensationReason;
    }

    /** When the booking was requested: start of the request-to-answer SLO clock (ADR-0019). */
    public Instant startedAt() {
        return startedAt;
    }

    public long version() {
        return version;
    }
}
