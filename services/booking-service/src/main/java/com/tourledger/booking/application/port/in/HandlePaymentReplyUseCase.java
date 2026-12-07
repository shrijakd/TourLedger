package com.tourledger.booking.application.port.in;

import com.tourledger.booking.domain.model.Ids.BookingId;

import java.util.UUID;

/**
 * Applies payment-service's answer to a ChargeCustomer / RefundPayment command to the booking and its saga.
 * Idempotent: a redelivered reply (same eventId) is skipped, and so is a second capture of the same payment.
 */
public interface HandlePaymentReplyUseCase {

    Outcome handle(PaymentReply reply);

    enum Outcome { APPLIED, DUPLICATE }

    /** The replies the saga understands, already translated from Avro by the inbound adapter. */
    sealed interface PaymentReply {

        UUID eventId();

        BookingId bookingId();

        record Captured(UUID eventId, BookingId bookingId, UUID paymentId) implements PaymentReply {
        }

        record Declined(UUID eventId, BookingId bookingId, String declineCode) implements PaymentReply {
        }

        record Refunded(UUID eventId, BookingId bookingId, UUID refundId) implements PaymentReply {
        }
    }
}
