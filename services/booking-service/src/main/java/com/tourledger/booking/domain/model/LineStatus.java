package com.tourledger.booking.domain.model;

/**
 * Lifecycle of one supplier line inside a booking.
 *
 * <pre>
 * PENDING ──► HOLD_REQUESTED ──► HELD ──► CONFIRMED
 *                  │   │           │          │
 *                  │   └► REJECTED │          │
 *                  └───────────────┴──────────┴──► RELEASED
 * </pre>
 *
 * <p>HOLD_REQUESTED exists because <b>a timeout is not a failure</b>. If the supplier call times out, the supplier
 * may or may not have held the room. The line stays HOLD_REQUESTED and must be compensated (released, idempotently)
 * before the booking may be declared FAILED. Treating a timeout as "rejected" is how phantom bookings are born.
 */
public enum LineStatus {
    /** Created, no supplier call made yet. Nothing to compensate. */
    PENDING,
    /** Hold call sent; outcome unknown until the supplier answers. Must be compensated if the saga aborts. */
    HOLD_REQUESTED,
    /** Supplier holds inventory for us (with a TTL). */
    HELD,
    /** Supplier confirmed; we owe them money from now on (subject to the cancellation policy). */
    CONFIRMED,
    /** Supplier definitively said no (sold out, closed). Terminal; nothing to compensate. */
    REJECTED,
    /** Hold or confirmation was cancelled at the supplier. Terminal. */
    RELEASED;

    public boolean canTransitionTo(LineStatus target) {
        return switch (this) {
            case PENDING -> target == HOLD_REQUESTED;
            case HOLD_REQUESTED -> target == HELD || target == REJECTED || target == RELEASED;
            case HELD -> target == CONFIRMED || target == RELEASED;
            case CONFIRMED -> target == RELEASED;
            case REJECTED, RELEASED -> false;
        };
    }

    /** True if the supplier might be holding inventory (or money) for us in this state, i.e. compensation is required. */
    public boolean mayHoldSupplierInventory() {
        return this == HOLD_REQUESTED || this == HELD || this == CONFIRMED;
    }

    public boolean isTerminal() {
        return this == REJECTED || this == RELEASED;
    }
}
