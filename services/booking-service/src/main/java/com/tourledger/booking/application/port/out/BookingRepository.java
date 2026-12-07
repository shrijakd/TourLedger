package com.tourledger.booking.application.port.out;

import com.tourledger.booking.domain.model.Booking;
import com.tourledger.booking.domain.model.BookingStatus;
import com.tourledger.booking.domain.model.Ids.BookingId;
import com.tourledger.booking.domain.model.Ids.CustomerId;
import com.tourledger.booking.domain.model.Ids.TourId;
import com.tourledger.booking.domain.model.PaymentState;
import com.tourledger.kernel.money.Money;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface BookingRepository {

    /**
     * Inserts a new aggregate. {@code requestKey}/{@code requestHash} may be null (no Idempotency-Key sent).
     *
     * @throws org.springframework.dao.DuplicateKeyException if the request key was used concurrently
     */
    void insert(Booking booking, String requestKey, String requestHash);

    Optional<Booking> find(BookingId id);

    /**
     * Saves status changes of the aggregate and its lines, if and only if the stored version still equals
     * {@code booking.version()}. The in-memory object is stale afterwards: reload before changing it again.
     *
     * @throws org.springframework.dao.OptimisticLockingFailureException on a concurrent update
     */
    void update(Booking booking);

    Optional<StoredRequest> findByRequestKey(String requestKey);

    /** The customer's most recent bookings, newest first. */
    List<BookingSummary> findByCustomer(CustomerId customerId, int limit);

    record BookingSummary(BookingId bookingId, TourId tourId, BookingStatus status, PaymentState payment,
                          Money totalSellPrice, Instant createdAt) {
    }

    record StoredRequest(BookingId bookingId, String requestHash) {
    }
}
