package com.tourledger.kernel.calendar;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * A country/supplier specific working-day calendar: a weekend definition plus public holidays.
 *
 * <p>The weekend is configurable on purpose. Saturday–Sunday is not universal: Israel uses Friday–Saturday,
 * several Gulf states moved from Thu–Fri to Fri–Sat to Sat–Sun in recent years. Supplier cancellation
 * deadlines ("free cancellation until 3 working days before arrival") must be computed in the
 * <em>supplier's</em> calendar, not the agency's.
 *
 * <p>Immutable and thread-safe.
 */
public final class WorkingDayCalendar {

    /** Hard stop for the day-walking loops; a calendar with no working day in 3 years is a config bug. */
    private static final int MAX_DAYS_SCANNED = 366 * 3;

    private final Set<DayOfWeek> weekend;
    private final Set<LocalDate> holidays;

    private WorkingDayCalendar(Set<DayOfWeek> weekend, Set<LocalDate> holidays) {
        if (weekend.size() >= DayOfWeek.values().length) {
            throw new IllegalArgumentException("A calendar needs at least one working weekday");
        }
        this.weekend = Set.copyOf(weekend);
        this.holidays = Set.copyOf(holidays);
    }

    public static WorkingDayCalendar of(Set<DayOfWeek> weekend, Collection<LocalDate> holidays) {
        Objects.requireNonNull(weekend, "weekend");
        Objects.requireNonNull(holidays, "holidays");
        return new WorkingDayCalendar(weekend.isEmpty() ? EnumSet.noneOf(DayOfWeek.class) : EnumSet.copyOf(weekend),
                Set.copyOf(holidays));
    }

    /** Saturday/Sunday weekend with the given public holidays. */
    public static WorkingDayCalendar saturdaySundayWeekend(Collection<LocalDate> holidays) {
        return of(EnumSet.of(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY), holidays);
    }

    public boolean isWorkingDay(LocalDate date) {
        Objects.requireNonNull(date, "date");
        return !weekend.contains(date.getDayOfWeek()) && !holidays.contains(date);
    }

    /**
     * Walks backwards from {@code date} and returns the {@code workingDays}-th working day strictly before it.
     * {@code minusWorkingDays(date, 0)} returns {@code date} unchanged.
     *
     * <p>Example (Sat/Sun weekend): {@code minusWorkingDays(Monday, 2)} → previous Thursday
     * (Friday is 1, Thursday is 2; Saturday and Sunday are skipped).
     */
    public LocalDate minusWorkingDays(LocalDate date, int workingDays) {
        return walk(date, workingDays, -1);
    }

    /** Mirror of {@link #minusWorkingDays}: the {@code workingDays}-th working day strictly after {@code date}. */
    public LocalDate plusWorkingDays(LocalDate date, int workingDays) {
        return walk(date, workingDays, +1);
    }

    /** First working day on or after {@code date} (e.g. a payout due on a holiday moves to the next working day). */
    public LocalDate nextWorkingDayOnOrAfter(LocalDate date) {
        Objects.requireNonNull(date, "date");
        LocalDate cursor = date;
        for (int scanned = 0; scanned <= MAX_DAYS_SCANNED; scanned++) {
            if (isWorkingDay(cursor)) {
                return cursor;
            }
            cursor = cursor.plusDays(1);
        }
        throw new IllegalStateException("No working day found within " + MAX_DAYS_SCANNED + " days of " + date);
    }

    private LocalDate walk(LocalDate date, int workingDays, int step) {
        Objects.requireNonNull(date, "date");
        if (workingDays < 0) {
            throw new IllegalArgumentException("workingDays must be >= 0 but was " + workingDays);
        }
        LocalDate cursor = date;
        int counted = 0;
        int scanned = 0;
        while (counted < workingDays) {
            cursor = cursor.plusDays(step);
            if (++scanned > MAX_DAYS_SCANNED) {
                throw new IllegalStateException("Calendar has too few working days to move " + workingDays + " days");
            }
            if (isWorkingDay(cursor)) {
                counted++;
            }
        }
        return cursor;
    }

    public Set<DayOfWeek> weekend() {
        return weekend;
    }

    public Set<LocalDate> holidays() {
        return holidays;
    }
}
