package com.tourledger.ledger.adapter.out.calendar;

import com.tourledger.kernel.calendar.WorkingDayCalendar;
import com.tourledger.ledger.application.port.out.WorkingCalendars;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Unknown country: Saturday/Sunday weekend, no holidays. */
@Component
@EnableConfigurationProperties(CalendarProperties.class)
class ConfigWorkingCalendars implements WorkingCalendars {

    private static final WorkingDayCalendar FALLBACK = WorkingDayCalendar.saturdaySundayWeekend(List.of());

    private final Map<String, WorkingDayCalendar> byCountry = new HashMap<>();

    ConfigWorkingCalendars(CalendarProperties properties) {
        properties.calendars().forEach((country, cfg) -> {
            var weekend = cfg.weekend() == null || cfg.weekend().isEmpty()
                    ? EnumSet.of(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY) : EnumSet.copyOf(cfg.weekend());
            byCountry.put(country.toUpperCase(Locale.ROOT),
                    WorkingDayCalendar.of(weekend, cfg.holidays() == null ? List.of() : cfg.holidays()));
        });
    }

    @Override
    public WorkingDayCalendar forCountry(String countryCode) {
        return countryCode == null ? FALLBACK : byCountry.getOrDefault(countryCode.toUpperCase(Locale.ROOT), FALLBACK);
    }
}
