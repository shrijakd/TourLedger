package com.tourledger.payment.application.port.in;

import com.tourledger.payment.domain.model.Payment;
import com.tourledger.payment.domain.model.Refund;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentQueries {

    Optional<Payment> payment(UUID paymentId);

    List<Payment> paymentsOfBooking(UUID bookingId);

    List<Refund> refundsOfPayment(UUID paymentId);

    /** Work still PENDING after {@code olderThan}: the list an operator watches (alert when not empty). */
    Unresolved unresolved(Duration olderThan);

    /** Everything that moved money on {@code date} (UTC): what the PSP will settle, and what ledger reconciles. */
    SettlementReport settlementReport(LocalDate date);

    record Unresolved(List<Payment> payments, List<Refund> refunds) {
    }

    record SettlementReport(LocalDate date, List<SettlementLine> lines) {
    }

    /** One money movement. {@code type} is CHARGE or REFUND; the amount is always positive. */
    record SettlementLine(String type, UUID id, UUID paymentId, UUID bookingId, String pspReference, long amountMinor,
                          String currency, Instant settledAt) {
    }
}
