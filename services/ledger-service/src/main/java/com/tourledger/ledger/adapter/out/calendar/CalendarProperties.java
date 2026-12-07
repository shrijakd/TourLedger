package com.tourledger.ledger.adapter.out.calendar;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** {@code tourledger.calendars.FR: { weekend: [SATURDAY, SUNDAY], holidays: [2026-12-25, ...] }} */
@ConfigurationProperties("tourledger")
public record CalendarProperties(Map<String, CountryCalendar> calendars) {

    public CalendarProperties {
        calendars = calendars == null ? Map.of() : Map.copyOf(calendars);
    }

    public record CountryCalendar(Set<DayOfWeek> weekend, List<LocalDate> holidays) {
    }
}
