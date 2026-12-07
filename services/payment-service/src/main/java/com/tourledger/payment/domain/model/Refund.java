package com.tourledger.payment.domain.model;

import com.tourledger.kernel.money.Money;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Money going back to the customer, created by a RefundPayment command (saga compensation). */
public final class Refund {

    private final UUID id;
    private final String idempotencyKey;
    private final String fingerprint;
    private final UUID paymentId;
    private final UUID bookingId;
    private final Money amount;
    private final String reason;
    private final String correlationId;
    private final String causationId;
    private RefundStatus status;
    private String pspReference;
    private int attempts;
    private Instant nextAttemptAt;
    private String lastError;
    private Instant completedAt;
    private final long version;

    private Refund(UUID id, String idempotencyKey, String fingerprint, UUID paymentId, UUID bookingId, Money amount,
                   String reason, String correlationId, String causationId, RefundStatus status, String pspReference,
                   int attempts, Instant nextAttemptAt, String lastError, Instant completedAt, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.idempotencyKey = Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        this.fingerprint = Objects.requireNonNull(fingerprint, "fingerprint");
        this.paymentId = Objects.requireNonNull(paymentId, "paymentId");
        this.bookingId = Objects.requireNonNull(bookingId, "bookingId");
        this.amount = Objects.requireNonNull(amount, "amount");
        this.reason = Objects.requireNonNull(reason, "reason");
        this.correlationId = Objects.requireNonNull(correlationId, "correlationId");
        this.causationId = Objects.requireNonNull(causationId, "causationId");
        this.status = Objects.requireNonNull(status, "status");
        this.pspReference = pspReference;
        this.attempts = attempts;
        this.nextAttemptAt = Objects.requireNonNull(nextAttemptAt, "nextAttemptAt");
        this.lastError = lastError;
        this.completedAt = completedAt;
        this.version = version;
    }

    /**
     * A refund of (part of) {@code payment}; the payment checks the amount and its own status. {@code dueAt}: when
     * the recovery poller may pick it up.
     */
    public static Refund request(UUID id, String idempotencyKey, Payment payment, Money amount, String reason,
                                 String correlationId, String causationId, Instant dueAt) {
        payment.checkRefundable(amount);
        return new Refund(id, idempotencyKey, fingerprint(payment.id(), amount, reason), payment.id(),
                payment.bookingId(), amount, reason, correlationId, causationId, RefundStatus.PENDING, null, 0, dueAt,
                null, null, 0);
    }

    public static Refund rehydrate(UUID id, String idempotencyKey, String fingerprint, UUID paymentId, UUID bookingId,
                                   Money amount, String reason, String correlationId, String causationId,
                                   RefundStatus status, String pspReference, int attempts, Instant nextAttemptAt,
                                   String lastError, Instant completedAt, long version) {
        return new Refund(id, idempotencyKey, fingerprint, paymentId, bookingId, amount, reason, correlationId,
                causationId, status, pspReference, attempts, nextAttemptAt, lastError, completedAt, version);
    }

    public static String fingerprint(UUID paymentId, Money amount, String reason) {
        return RequestFingerprint.of("refund", paymentId, amount.amountMinor(), amount.currencyCode(), reason);
    }

    public boolean sameRequestAs(String otherFingerprint) {
        return fingerprint.equals(otherFingerprint);
    }

    public void succeeded(String pspReference, Instant at) {
        if (status != RefundStatus.PENDING) {
            throw new PaymentRuleViolation("refund " + id + " is already " + status);
        }
        if (pspReference == null || pspReference.isBlank()) {
            throw new PaymentRuleViolation("a refund needs the PSP reference (reconciliation key)");
        }
        this.status = RefundStatus.SUCCEEDED;
        this.pspReference = pspReference;
        this.completedAt = at;
        this.lastError = null;
    }

    public void outcomeUnknown(String error, Instant retryAt) {
        if (status != RefundStatus.PENDING) {
            throw new PaymentRuleViolation("refund " + id + " is already " + status);
        }
        this.lastError = error;
        this.nextAttemptAt = retryAt;
    }

    /** @return true if this refund returns the whole payment (only full refunds exist so far) */
    public boolean refundsAllOf(Payment payment) {
        return amount.equals(payment.amount());
    }

    public boolean outcomeUnknown() {
        return status == RefundStatus.PENDING && lastError != null;
    }

    public UUID id() { return id; }
    public String idempotencyKey() { return idempotencyKey; }
    public String fingerprint() { return fingerprint; }
    public UUID paymentId() { return paymentId; }
    public UUID bookingId() { return bookingId; }
    public Money amount() { return amount; }
    public String reason() { return reason; }
    public String correlationId() { return correlationId; }
    public String causationId() { return causationId; }
    public RefundStatus status() { return status; }
    public Optional<String> pspReference() { return Optional.ofNullable(pspReference); }
    public int attempts() { return attempts; }
    public Instant nextAttemptAt() { return nextAttemptAt; }
    public Optional<String> lastError() { return Optional.ofNullable(lastError); }
    public Optional<Instant> completedAt() { return Optional.ofNullable(completedAt); }
    public long version() { return version; }
}
