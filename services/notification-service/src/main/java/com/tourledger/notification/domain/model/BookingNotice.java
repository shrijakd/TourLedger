package com.tourledger.notification.domain.model;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * What the notification context needs to know about a booking event: the anti-corruption layer (the Kafka adapter)
 * translates Avro events into this, so the domain never sees the wire format.
 *
 * @param detail free text used in the message, e.g. the total price or the failure reason
 */
public record BookingNotice(UUID eventId, NotificationType type, UUID bookingId, String customerId,
                            Instant occurredAt, String detail) {

    public BookingNotice {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(bookingId, "bookingId");
        Objects.requireNonNull(occurredAt, "occurredAt");
        if (customerId == null || customerId.isBlank()) {
            throw new IllegalArgumentException("customerId must not be blank");
        }
    }
}
