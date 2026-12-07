package com.tourledger.booking.adapter.out.calendar;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Per-country working calendars, keyed by ISO country code:
 * <pre>
 * tourledger.calendars:
 *   FR: { weekend: [SATURDAY, SUNDAY], holidays: [2027-05-01, 2027-05-06, ...] }
 * </pre>
 * Config keeps Phase 2 simple and reviewable; a holiday table or an external holiday API can replace this adapter
 * without touching the domain (it only sees {@code WorkingCalendarProvider}).
 */
@ConfigurationProperties("tourledger")
public record CalendarProperties(Map<String, CountryCalendar> calendars) {

    public CalendarProperties {
        calendars = calendars == null ? Map.of() : Map.copyOf(calendars);
    }

    public record CountryCalendar(Set<DayOfWeek> weekend, List<LocalDate> holidays) {
    }
}
