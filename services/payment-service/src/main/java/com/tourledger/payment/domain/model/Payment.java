package com.tourledger.payment.domain.model;

import com.tourledger.kernel.money.Money;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * One charge of a customer, created by a ChargeCustomer command. Its idempotency key is also the key sent to the
 * payment provider (PSP), which is what makes "call again" safe: the PSP answers a repeated key with the original
 * result instead of charging twice.
 */
public final class Payment {

    private final UUID id;
    private final String idempotencyKey;
    private final String fingerprint;
    private final UUID bookingId;
    private final String customerId;
    private final Money amount;
    private final String paymentMethodToken;
    private final String correlationId;
    private final String causationId;
    private PaymentStatus status;
    private String pspReference;
    private String declineCode;
    private int attempts;
    private Instant nextAttemptAt;
    private String lastError;
    private Instant capturedAt;
    private Instant completedAt;
    private final long version;

    private Payment(UUID id, String idempotencyKey, String fingerprint, UUID bookingId, String customerId, Money amount,
                    String paymentMethodToken, String correlationId, String causationId, PaymentStatus status,
                    String pspReference, String declineCode, int attempts, Instant nextAttemptAt, String lastError,
                    Instant capturedAt, Instant completedAt, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.idempotencyKey = Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        this.fingerprint = Objects.requireNonNull(fingerprint, "fingerprint");
        this.bookingId = Objects.requireNonNull(bookingId, "bookingId");
        this.customerId = Objects.requireNonNull(customerId, "customerId");
        this.amount = Objects.requireNonNull(amount, "amount");
        this.paymentMethodToken = Objects.requireNonNull(paymentMethodToken, "paymentMethodToken");
        this.correlationId = Objects.requireNonNull(correlationId, "correlationId");
        this.causationId = Objects.requireNonNull(causationId, "causationId");
        this.status = Objects.requireNonNull(status, "status");
        this.pspReference = pspReference;
        this.declineCode = declineCode;
        this.attempts = attempts;
        this.nextAttemptAt = Objects.requireNonNull(nextAttemptAt, "nextAttemptAt");
        this.lastError = lastError;
        this.capturedAt = capturedAt;
        this.completedAt = completedAt;
        this.version = version;
    }

    /**
     * A new charge, not yet sent to the PSP. {@code dueAt}: when the recovery poller may pick it up; the after-commit
     * kick normally processes it before that.
     */
    public static Payment request(UUID id, String idempotencyKey, UUID bookingId, String customerId, Money amount,
                                  String paymentMethodToken, String correlationId, String causationId, Instant dueAt) {
        if (!amount.isPositive()) {
            throw new PaymentRuleViolation("a charge must be positive, got " + amount);
        }
        if (paymentMethodToken.isBlank()) {
            throw new PaymentRuleViolation("a charge needs a payment method token");
        }
        return new Payment(id, idempotencyKey, fingerprint(bookingId, customerId, amount, paymentMethodToken),
                bookingId, customerId, amount, paymentMethodToken, correlationId, causationId, PaymentStatus.PENDING,
                null, null, 0, dueAt, null, null, null, 0);
    }

    public static Payment rehydrate(UUID id, String idempotencyKey, String fingerprint, UUID bookingId, String customerId,
                                    Money amount, String paymentMethodToken, String correlationId, String causationId,
                                    PaymentStatus status, String pspReference, String declineCode, int attempts,
                                    Instant nextAttemptAt, String lastError, Instant capturedAt, Instant completedAt,
                                    long version) {
        return new Payment(id, idempotencyKey, fingerprint, bookingId, customerId, amount, paymentMethodToken,
                correlationId, causationId, status, pspReference, declineCode, attempts, nextAttemptAt, lastError,
                capturedAt, completedAt, version);
    }

    public static String fingerprint(UUID bookingId, String customerId, Money amount, String paymentMethodToken) {
        return RequestFingerprint.of("charge", bookingId, customerId, amount.amountMinor(), amount.currencyCode(),
                paymentMethodToken);
    }

    /** @return true if {@code otherFingerprint} describes the request this payment was created for */
    public boolean sameRequestAs(String otherFingerprint) {
        return fingerprint.equals(otherFingerprint);
    }

    public void captured(String pspReference, Instant at) {
        requireStatus(PaymentStatus.PENDING, "capture");
        if (pspReference == null || pspReference.isBlank()) {
            throw new PaymentRuleViolation("a captured payment needs the PSP reference (reconciliation key)");
        }
        this.status = PaymentStatus.CAPTURED;
        this.pspReference = pspReference;
        this.capturedAt = at;
        this.completedAt = at;
        this.lastError = null;
    }

    public void declined(String declineCode, Instant at) {
        requireStatus(PaymentStatus.PENDING, "decline");
        this.status = PaymentStatus.DECLINED;
        this.declineCode = declineCode == null || declineCode.isBlank() ? "DECLINED" : declineCode;
        this.completedAt = at;
        this.lastError = null;
    }

    /** The PSP call failed in a way that tells us nothing about the charge. Stay PENDING, look again later. */
    public void outcomeUnknown(String error, Instant retryAt) {
        requireStatus(PaymentStatus.PENDING, "record an unknown outcome for");
        this.lastError = error;
        this.nextAttemptAt = retryAt;
    }

    /** A refund may only be requested for captured money, in its currency, up to the captured amount. */
    public void checkRefundable(Money refund) {
        requireStatus(PaymentStatus.CAPTURED, "refund");
        if (!refund.currency().equals(amount.currency())) {
            throw new PaymentRuleViolation("refund currency " + refund.currencyCode() + " differs from payment "
                    + amount.currencyCode());
        }
        if (!refund.isPositive() || refund.compareTo(amount) > 0) {
            throw new PaymentRuleViolation("refund " + refund + " must be positive and at most " + amount);
        }
    }

    public void refunded(Instant at) {
        requireStatus(PaymentStatus.CAPTURED, "mark refunded");
        this.status = PaymentStatus.REFUNDED;
        this.completedAt = at;
    }

    private void requireStatus(PaymentStatus expected, String action) {
        if (status != expected) {
            throw new PaymentRuleViolation("cannot " + action + " payment " + id + " in status " + status);
        }
    }

    public boolean outcomeUnknown() {
        return status == PaymentStatus.PENDING && lastError != null;
    }

    public UUID id() { return id; }
    public String idempotencyKey() { return idempotencyKey; }
    public String fingerprint() { return fingerprint; }
    public UUID bookingId() { return bookingId; }
    public String customerId() { return customerId; }
    public Money amount() { return amount; }
    public String paymentMethodToken() { return paymentMethodToken; }
    public String correlationId() { return correlationId; }
    public String causationId() { return causationId; }
    public PaymentStatus status() { return status; }
    public Optional<String> pspReference() { return Optional.ofNullable(pspReference); }
    public Optional<String> declineCode() { return Optional.ofNullable(declineCode); }
    public int attempts() { return attempts; }
    public Instant nextAttemptAt() { return nextAttemptAt; }
    public Optional<String> lastError() { return Optional.ofNullable(lastError); }
    public Optional<Instant> capturedAt() { return Optional.ofNullable(capturedAt); }
    public Optional<Instant> completedAt() { return Optional.ofNullable(completedAt); }
    public long version() { return version; }
}
