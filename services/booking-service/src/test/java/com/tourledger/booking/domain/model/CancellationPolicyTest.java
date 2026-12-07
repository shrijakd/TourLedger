package com.tourledger.booking.domain.model;

import com.tourledger.kernel.calendar.WorkingDayCalendar;
import com.tourledger.kernel.money.Money;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CancellationPolicyTest {

    private static final WorkingDayCalendar CAL = WorkingDayCalendar.saturdaySundayWeekend(List.of());
    private static final LocalDate MONDAY_SERVICE = LocalDate.of(2027, 5, 3);
    private static final Money COST = Money.of("1000.00", "EUR");
    private static final CancellationPolicy THREE_DAYS_THEN_50 = new CancellationPolicy(3, 50);

    @ParameterizedTest(name = "cancel on {0} -> penalty {1}")
    @CsvSource({
            "2027-04-27, 0.00",     // Tue: before deadline
            "2027-04-28, 0.00",     // Wed: deadline day itself is still free (Mon - Fri, Thu, Wed)
            "2027-04-29, 500.00",   // Thu: after deadline -> 50%
            "2027-05-02, 500.00",   // Sun before service
            "2027-05-03, 1000.00",  // service day: no-show = 100%
            "2027-05-04, 1000.00"   // after service
    })
    void penaltyDependsOnWorkingDayDeadline(LocalDate cancelledOn, String expectedPenalty) {
        assertThat(THREE_DAYS_THEN_50.penaltyFor(COST, MONDAY_SERVICE, cancelledOn, CAL))
                .isEqualTo(Money.of(expectedPenalty, "EUR"));
    }
}
