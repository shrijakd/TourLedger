package com.tourledger.booking.domain.model;

/** A state machine was asked to make a move it does not allow (e.g. confirm a line that was never held). */
public class IllegalStateTransitionException extends DomainRuleViolation {

    public IllegalStateTransitionException(String subject, Enum<?> from, Enum<?> to) {
        super("%s cannot move from %s to %s".formatted(subject, from, to));
    }
}
