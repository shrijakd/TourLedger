package com.tourledger.booking.application.port.in;

import com.tourledger.booking.application.saga.SagaInstance;
import com.tourledger.booking.domain.model.Booking;
import com.tourledger.booking.domain.model.CancellationQuote;
import com.tourledger.booking.application.port.out.BookingRepository.BookingSummary;
import com.tourledger.booking.domain.model.Ids.BookingId;
import com.tourledger.booking.domain.model.Ids.CustomerId;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface BookingQueries {

    Optional<BookingView> get(BookingId id);

    /** What cancelling on {@code date} would cost, line by line, on each supplier's working-day calendar. */
    CancellationQuote quoteCancellation(BookingId id, LocalDate date);

    /** The customer's most recent bookings, newest first. */
    List<BookingSummary> listForCustomer(CustomerId customerId, int limit);

    record BookingView(Booking booking, SagaInstance saga) {
    }
}
