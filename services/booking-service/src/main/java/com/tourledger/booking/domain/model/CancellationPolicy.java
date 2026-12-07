package com.tourledger.booking.domain.model;

import com.tourledger.kernel.calendar.WorkingDayCalendar;
import com.tourledger.kernel.money.Money;

import java.time.LocalDate;

/**
 * A supplier's cancellation terms, e.g. "free until 3 working days before service, 50% afterwards".
 *
 * <p>The deadline is counted in WORKING days of the supplier's own calendar. "3 days before a Monday arrival" is
 * Wednesday, not Friday, and a public holiday in the supplier's country pushes it earlier still. Getting this wrong
 * means paying penalties the agency thought it had avoided.
 *
 * <p>Dates are the supplier's local dates; converting "now" to the supplier's zone is the caller's job.
 */
public record CancellationPolicy(int freeCancellationWorkingDays, int penaltyPercentAfterDeadline) {

    public CancellationPolicy {
        if (freeCancellationWorkingDays < 0) {
            throw new DomainRuleViolation("freeCancellationWorkingDays must be >= 0");
        }
        if (penaltyPercentAfterDeadline < 0 || penaltyPercentAfterDeadline > 100) {
            throw new DomainRuleViolation("penaltyPercentAfterDeadline must be 0..100");
        }
    }

    public static CancellationPolicy nonRefundable() {
        return new CancellationPolicy(0, 100);
    }

    /** Last day on which the line can be cancelled free of charge (inclusive). */
    public LocalDate deadline(LocalDate serviceDate, WorkingDayCalendar supplierCalendar) {
        return supplierCalendar.minusWorkingDays(serviceDate, freeCancellationWorkingDays);
    }

    /**
     * Penalty owed to the supplier if cancelled on {@code cancellationDate}.
     * Cancelling on or after the service date is a no-show and costs 100%.
     */
    public Money penaltyFor(Money cost, LocalDate serviceDate, LocalDate cancellationDate,
                            WorkingDayCalendar supplierCalendar) {
        if (!cancellationDate.isBefore(serviceDate)) {
            return cost;
        }
        if (!cancellationDate.isAfter(deadline(serviceDate, supplierCalendar))) {
            return Money.zero(cost.currency());
        }
        return cost.percent(penaltyPercentAfterDeadline);
    }
}
