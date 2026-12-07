package com.tourledger.payment.domain.model;

/**
 * <pre>
 * PENDING ──► CAPTURED ──► REFUNDED
 *    └─────► DECLINED
 * </pre>
 * PENDING covers both "not sent to the PSP yet" and "sent, but the outcome is unknown" (timeout, lost response):
 * the two are handled the same way, by asking the PSP, so they need no separate states. {@link Payment#outcomeUnknown()}
 * tells them apart for operators.
 */
public enum PaymentStatus {
    PENDING, CAPTURED, DECLINED, REFUNDED;

    public boolean isFinal() {
        return this != PENDING;
    }
}
