package com.tourledger.booking.domain.model;

/**
 * Business status of a booking, as the customer sees it. Deliberately separate from the saga's technical state
 * (which step is running, retry counters...), which lives in the saga instance, not in the aggregate.
 *
 * <pre>
 * PENDING ──► CONFIRMED ──► CANCELLING ──► CANCELLED
 *    │
 *    └──────► FAILED   (only after every supplier side effect is compensated)
 * </pre>
 */
public enum BookingStatus {
    PENDING,
    CONFIRMED,
    FAILED,
    CANCELLING,
    CANCELLED;

    public boolean canTransitionTo(BookingStatus target) {
        return switch (this) {
            case PENDING -> target == CONFIRMED || target == FAILED;
            case CONFIRMED -> target == CANCELLING;
            case CANCELLING -> target == CANCELLED;
            case FAILED, CANCELLED -> false;
        };
    }
}
