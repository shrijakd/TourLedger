package com.tourledger.kernel.calendar;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkingDayCalendarTest {

    // 2026-12-25 (Fri) Christmas, 2026-12-28 (Mon) fictional bank holiday
    private final WorkingDayCalendar calendar = WorkingDayCalendar.saturdaySundayWeekend(
            List.of(LocalDate.of(2026, 12, 25), LocalDate.of(2026, 12, 28)));

    @ParameterizedTest(name = "{0} minus {1} working days = {2}")
    @CsvSource({
            // Plain week: Thu 2026-12-10 minus 2 -> Tue 2026-12-08
            "2026-12-10, 2, 2026-12-08",
            // Across a weekend: Mon 2026-12-14 minus 2 -> Thu 2026-12-10
            "2026-12-14, 2, 2026-12-10",
            // Across weekend + 2 holidays: Tue 2026-12-29 minus 1 -> Thu 2026-12-24
            "2026-12-29, 1, 2026-12-24",
            // Zero working days returns the same date even if it is a weekend
            "2026-12-12, 0, 2026-12-12"
    })
    void minusWorkingDaysSkipsWeekendsAndHolidays(LocalDate from, int days, LocalDate expected) {
        assertThat(calendar.minusWorkingDays(from, days)).isEqualTo(expected);
    }

    @Test
    void plusWorkingDaysMirrorsMinus() {
        // Thu 2026-12-24 plus 1 -> skips Fri(holiday), Sat, Sun, Mon(holiday) -> Tue 2026-12-29
        assertThat(calendar.plusWorkingDays(LocalDate.of(2026, 12, 24), 1)).isEqualTo(LocalDate.of(2026, 12, 29));
    }

    @Test
    void nextWorkingDayOnOrAfterRollsForwardOverHolidays() {
        assertThat(calendar.nextWorkingDayOnOrAfter(LocalDate.of(2026, 12, 25))).isEqualTo(LocalDate.of(2026, 12, 29));
        assertThat(calendar.nextWorkingDayOnOrAfter(LocalDate.of(2026, 12, 29))).isEqualTo(LocalDate.of(2026, 12, 29));
    }

    @Test
    void supportsNonWesternWeekends() {
        // Friday-Saturday weekend (e.g. Israel): Sun 2026-12-13 minus 1 -> Thu 2026-12-10
        WorkingDayCalendar friSat = WorkingDayCalendar.of(EnumSet.of(DayOfWeek.FRIDAY, DayOfWeek.SATURDAY), Set.of());
        assertThat(friSat.minusWorkingDays(LocalDate.of(2026, 12, 13), 1)).isEqualTo(LocalDate.of(2026, 12, 10));
        assertThat(friSat.isWorkingDay(LocalDate.of(2026, 12, 13))).isTrue(); // Sunday is a working day
    }

    @Test
    void rejectsCalendarWithoutWorkingDays() {
        assertThatThrownBy(() -> WorkingDayCalendar.of(EnumSet.allOf(DayOfWeek.class), Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNegativeDayCounts() {
        assertThatThrownBy(() -> calendar.minusWorkingDays(LocalDate.of(2026, 12, 10), -1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
