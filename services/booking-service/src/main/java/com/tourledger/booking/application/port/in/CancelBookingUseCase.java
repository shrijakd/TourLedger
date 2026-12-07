package com.tourledger.booking.application.port.in;

import com.tourledger.booking.domain.model.Booking;
import com.tourledger.booking.domain.model.Ids.BookingId;

/**
 * The customer cancels a CONFIRMED booking. The quote (penalties per line on each supplier's working-day calendar)
 * is fixed today and stored; the saga then refunds the customer and releases every supplier line asynchronously
 * (HTTP 202). Cancelling a booking that is already CANCELLING or CANCELLED returns it unchanged ({@code replayed}),
 * so a client may safely retry.
 */
public interface CancelBookingUseCase {

    CancellationResult cancel(BookingId bookingId, String reason);

    record CancellationResult(Booking booking, boolean replayed) {
    }
}
