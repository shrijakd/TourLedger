package com.tourledger.booking.domain.model;

import java.util.Objects;
import java.util.UUID;

/**
 * Typed identifiers. A method taking {@code (BookingId, LineId)} cannot be called with the arguments swapped,
 * which a {@code (UUID, UUID)} signature happily allows.
 */
public final class Ids {

    private Ids() {
    }

    public record BookingId(UUID value) {
        public BookingId {
            Objects.requireNonNull(value, "bookingId");
        }

        public static BookingId newId() {
            return new BookingId(UUID.randomUUID());
        }

        @Override
        public String toString() {
            return value.toString();
        }
    }

    public record TourId(UUID value) {
        public TourId {
            Objects.requireNonNull(value, "tourId");
        }

        public static TourId newId() {
            return new TourId(UUID.randomUUID());
        }
    }

    public record SegmentId(UUID value) {
        public SegmentId {
            Objects.requireNonNull(value, "segmentId");
        }

        public static SegmentId newId() {
            return new SegmentId(UUID.randomUUID());
        }
    }

    public record LineId(UUID value) {
        public LineId {
            Objects.requireNonNull(value, "lineId");
        }

        public static LineId newId() {
            return new LineId(UUID.randomUUID());
        }
    }

    public record CustomerId(String value) {
        public CustomerId {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("customerId must not be blank");
            }
        }
    }
}
