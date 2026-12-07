package com.tourledger.ledger.application.port.out;

import com.tourledger.kernel.calendar.WorkingDayCalendar;

public interface WorkingCalendars {

    WorkingDayCalendar forCountry(String countryCode);
}
