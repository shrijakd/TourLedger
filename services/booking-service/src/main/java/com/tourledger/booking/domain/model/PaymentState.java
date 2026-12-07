package com.tourledger.booking.domain.model;

/**
 * Where the customer's money for a booking is, as far as the booking knows (payment-service owns the payment).
 *
 * <pre>
 * NOT_REQUESTED ──► CHARGE_REQUESTED ──► CAPTURED ──► REFUND_REQUESTED ──► REFUNDED
 *                          │
 *                          └──► DECLINED
 * </pre>
 *
 * <p>CHARGE_REQUESTED is the money twin of a line's HOLD_REQUESTED: the command is on its way and the money may or may
 * not be taken. A booking can be FAILED only when no customer money can still be with us: never charged, declined,
 * or refunded.
 */
public enum PaymentState {
    NOT_REQUESTED,
    CHARGE_REQUESTED,
    CAPTURED,
    DECLINED,
    REFUND_REQUESTED,
    REFUNDED;

    public boolean canTransitionTo(PaymentState target) {
        return switch (this) {
            case NOT_REQUESTED -> target == CHARGE_REQUESTED;
            case CHARGE_REQUESTED -> target == CAPTURED || target == DECLINED;
            case CAPTURED -> target == REFUND_REQUESTED;
            case REFUND_REQUESTED -> target == REFUNDED;
            case DECLINED, REFUNDED -> false;
        };
    }

    /** True while customer money is, or may soon be, with us: the booking must not be declared FAILED. */
    public boolean mayHoldCustomerMoney() {
        return this == CHARGE_REQUESTED || this == CAPTURED || this == REFUND_REQUESTED;
    }
}
