package com.tourledger.booking.domain.model;

import com.tourledger.booking.domain.model.Ids.SegmentId;
import com.tourledger.booking.domain.model.Ids.TourId;
import com.tourledger.kernel.calendar.WorkingDayCalendar;
import com.tourledger.kernel.money.Money;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * A realistic 5-day group tour: Paris (FR) 3–6 May 2027, then Brussels (BE) 6–8 May 2027.
 * 2027-05-03 is a Monday; 2027-05-06 is Ascension Day (public holiday in both countries).
 */
final class BookingFixtures {

    static final SegmentId PARIS = SegmentId.newId();
    static final SegmentId BRUSSELS = SegmentId.newId();

    static final LocalDate MON_3_MAY = LocalDate.of(2027, 5, 3);
    static final LocalDate TUE_4_MAY = LocalDate.of(2027, 5, 4);
    static final LocalDate FRI_7_MAY = LocalDate.of(2027, 5, 7);

    static final Tour TOUR = Tour.of(TourId.newId(), "EU-CLASSIC-27", "European Classics", MON_3_MAY,
            LocalDate.of(2027, 5, 8),
            List.of(new CitySegment(PARIS, "Paris", "FR", MON_3_MAY, LocalDate.of(2027, 5, 6)),
                    new CitySegment(BRUSSELS, "Brussels", "BE", LocalDate.of(2027, 5, 6), LocalDate.of(2027, 5, 8))));

    /** France: extra (fictional) closure on Thu 29 Apr + Ascension. Belgium: Ascension. */
    static final WorkingCalendarProvider CALENDARS = country -> Map.of(
            "FR", WorkingDayCalendar.saturdaySundayWeekend(List.of(LocalDate.of(2027, 4, 29), LocalDate.of(2027, 5, 6))),
            "BE", WorkingDayCalendar.saturdaySundayWeekend(List.of(LocalDate.of(2027, 5, 6)))
    ).get(country);

    /** 20 hotel rooms in Paris: free cancellation until 3 working days before, then 50%. */
    static LineRequest hotelParis() {
        return new LineRequest(PARIS, SupplierType.HOTEL, "HTL-PAR-001", "DBL-STD", MON_3_MAY, 20,
                Money.of("100.00", "EUR"), Money.of("130.00", "EUR"), new CancellationPolicy(3, 50));
    }

    /** Coach day in Paris: free until 1 working day before, then 100%. */
    static LineRequest coachParis() {
        return new LineRequest(PARIS, SupplierType.COACH, "BUS-FR-42", "COACH-49", TUE_4_MAY, 1,
                Money.of("800.00", "EUR"), Money.of("1000.00", "EUR"), new CancellationPolicy(1, 100));
    }

    /** Local guide in Brussels: free until 2 working days before, then 100%. */
    static LineRequest guideBrussels() {
        return new LineRequest(BRUSSELS, SupplierType.GUIDE, "GDE-BRU-7", "FULL-DAY-EN", FRI_7_MAY, 1,
                Money.of("250.00", "EUR"), Money.of("300.00", "EUR"), new CancellationPolicy(2, 100));
    }

    static Booking newBooking() {
        return Booking.request(Ids.BookingId.newId(), TOUR, new Ids.CustomerId("agency-42"), "tok_visa",
                List.of(hotelParis(), coachParis(), guideBrussels()));
    }

    private BookingFixtures() {
    }
}
