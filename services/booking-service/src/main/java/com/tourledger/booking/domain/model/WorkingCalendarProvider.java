package com.tourledger.booking.domain.model;

import com.tourledger.kernel.calendar.WorkingDayCalendar;

/**
 * Domain-level port: resolves the working-day calendar of a supplier's country.
 * Implemented by an adapter (holiday table / external holiday API) so the domain stays framework-free.
 */
@FunctionalInterface
public interface WorkingCalendarProvider {

    WorkingDayCalendar forCountry(String countryCode);
}
