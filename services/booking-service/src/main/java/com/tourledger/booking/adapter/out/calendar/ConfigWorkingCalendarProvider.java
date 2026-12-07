package com.tourledger.booking.adapter.out.calendar;

import com.tourledger.booking.domain.model.WorkingCalendarProvider;
import com.tourledger.kernel.calendar.WorkingDayCalendar;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Builds one immutable {@link WorkingDayCalendar} per configured country at startup. Unknown countries fall back to a
 * Saturday/Sunday weekend with no holidays, which gives a LATER (customer-friendlier) free-cancellation deadline than
 * reality might; acceptable for a demo, and it is logged as a config gap in production setups.
 */
@Component
class ConfigWorkingCalendarProvider implements WorkingCalendarProvider {

    private static final WorkingDayCalendar FALLBACK = WorkingDayCalendar.saturdaySundayWeekend(List.of());

    private final Map<String, WorkingDayCalendar> byCountry = new HashMap<>();

    ConfigWorkingCalendarProvider(CalendarProperties properties) {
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
