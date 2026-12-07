package com.tourledger.payment.application.service;

import com.tourledger.payment.application.port.in.PaymentQueries;
import com.tourledger.payment.application.port.out.PaymentRepository;
import com.tourledger.payment.application.port.out.RefundRepository;
import com.tourledger.payment.domain.model.Payment;
import com.tourledger.payment.domain.model.Refund;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@Transactional(readOnly = true)
class PaymentQueryService implements PaymentQueries {

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final Clock clock;

    PaymentQueryService(PaymentRepository payments, RefundRepository refunds, Clock clock) {
        this.payments = payments;
        this.refunds = refunds;
        this.clock = clock;
    }

    @Override
    public Optional<Payment> payment(UUID paymentId) {
        return payments.findById(paymentId);
    }

    @Override
    public List<Payment> paymentsOfBooking(UUID bookingId) {
        return payments.findByBooking(bookingId);
    }

    @Override
    public List<Refund> refundsOfPayment(UUID paymentId) {
        return refunds.findByPayment(paymentId);
    }

    @Override
    public Unresolved unresolved(Duration olderThan) {
        var cutoff = clock.instant().minus(olderThan);
        return new Unresolved(payments.findPendingCreatedBefore(cutoff), refunds.findPendingCreatedBefore(cutoff));
    }

    /** Business dates are UTC days, the same convention ledger uses for journal entries. */
    @Override
    public SettlementReport settlementReport(LocalDate date) {
        var from = date.atStartOfDay(ZoneOffset.UTC).toInstant();
        var to = date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        return new SettlementReport(date, payments.settlements(from, to));
    }
}
