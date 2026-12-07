package com.tourledger.notification.application.port.in;

import com.tourledger.notification.domain.model.BookingNotice;

/** Turns a booking event into a pending notification. Idempotent per event id. */
public interface HandleBookingEventUseCase {

    Outcome handle(BookingNotice notice);

    enum Outcome {
        CREATED,
        /** This event was processed before (redelivery, replay): nothing done. */
        DUPLICATE
    }
}
