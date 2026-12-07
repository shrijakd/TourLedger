package com.tourledger.booking.application.port.in;

import com.tourledger.booking.domain.model.Ids.BookingId;
import com.tourledger.booking.domain.model.Ids.CustomerId;
import com.tourledger.booking.domain.model.Ids.TourId;
import com.tourledger.booking.domain.model.LineRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * Accept a booking request: persist the booking (PENDING) and its saga atomically, then let the saga run
 * asynchronously. Returns as soon as the request is durable (HTTP 202).
 */
public interface RequestBookingUseCase {

    RequestBookingResult request(RequestBookingCommand command);

    /**
     * @param idempotencyKey     optional; when present, retries of the same request return the same booking
     * @param paymentMethodToken opaque PSP token, charged once every supplier line is held
     */
    record RequestBookingCommand(String idempotencyKey, TourId tourId, CustomerId customerId,
                                 String paymentMethodToken, List<LineRequest> lines) {

        public String fingerprint() {
            StringBuilder canonical = new StringBuilder()
                    .append(tourId.value()).append('|').append(customerId.value())
                    .append('|').append(paymentMethodToken);
            for (LineRequest l : lines) {
                canonical.append('|').append(l.segmentId().value()).append(',').append(l.supplierType())
                        .append(',').append(l.supplierId()).append(',').append(l.productCode())
                        .append(',').append(l.serviceDate()).append(',').append(l.quantity())
                        .append(',').append(l.unitCost()).append(',').append(l.unitSellPrice())
                        .append(',').append(l.cancellationPolicy());
            }
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256")
                        .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
                return HexFormat.of().formatHex(digest);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** @param replayed true if this is an idempotent replay of an earlier request with the same key */
    record RequestBookingResult(BookingId bookingId, boolean replayed) {
    }
}
