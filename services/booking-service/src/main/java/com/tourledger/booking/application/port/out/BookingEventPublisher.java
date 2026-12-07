package com.tourledger.booking.application.port.out;

import com.tourledger.booking.application.saga.SagaInstance;
import com.tourledger.booking.domain.model.Booking;

/**
 * Driven port for integration events about bookings. Implemented by the transactional outbox (ADR-0002):
 * every method MUST be called inside the transaction that changes the booking, so the event exists if and only if
 * that change committed. Implementations refuse to run outside a transaction.
 */
public interface BookingEventPublisher {

    /** The booking was accepted and its saga started. */
    void bookingRequested(Booking booking, SagaInstance saga);

    /** Every line is confirmed at its supplier. */
    void bookingConfirmed(Booking booking, SagaInstance saga);

    /** The saga failed and EVERY side effect has been compensated. Never published before that. */
    void bookingFailed(Booking booking, SagaInstance saga);

    /** A customer cancellation is complete: every line released and the refund (if any) done. */
    void bookingCancelled(Booking booking, SagaInstance saga);
}
