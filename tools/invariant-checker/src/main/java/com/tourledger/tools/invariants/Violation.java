package com.tourledger.tools.invariants;

/**
 * One broken rule for one subject (a booking id, an inventory row, a currency...).
 *
 * <p>{@link Kind#SAFETY}: must never be true, not even for a moment (a double charge, a lost booking). {@link
 * Kind#LIVENESS}: must become true eventually (the ledger has caught up, every booking has a final answer); the
 * checker waits for those to clear.
 */
public record Violation(String invariant, Kind kind, String subject, String detail) {

    public enum Kind { SAFETY, LIVENESS }

    static Violation safety(String invariant, Object subject, String detail, Object... args) {
        return new Violation(invariant, Kind.SAFETY, String.valueOf(subject), detail.formatted(args));
    }

    static Violation liveness(String invariant, Object subject, String detail, Object... args) {
        return new Violation(invariant, Kind.LIVENESS, String.valueOf(subject), detail.formatted(args));
    }
}
