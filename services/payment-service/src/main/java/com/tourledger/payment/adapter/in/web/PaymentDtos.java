package com.tourledger.payment.adapter.in.web;

import com.tourledger.payment.domain.model.Payment;
import com.tourledger.payment.domain.model.Refund;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

final class PaymentDtos {

    private PaymentDtos() {
    }

    record PaymentResponse(UUID id, UUID bookingId, String idempotencyKey, String status, MoneyDto amount,
                           String pspReference, String declineCode, int attempts, boolean outcomeUnknown,
                           String lastError, Instant capturedAt, List<RefundResponse> refunds) {

        static PaymentResponse of(Payment p, List<Refund> refunds) {
            return new PaymentResponse(p.id(), p.bookingId(), p.idempotencyKey(), p.status().name(),
                    MoneyDto.of(p.amount()), p.pspReference().orElse(null), p.declineCode().orElse(null), p.attempts(),
                    p.outcomeUnknown(), p.lastError().orElse(null), p.capturedAt().orElse(null),
                    refunds.stream().map(RefundResponse::of).toList());
        }
    }

    record RefundResponse(UUID id, UUID paymentId, String idempotencyKey, String status, MoneyDto amount, String reason,
                          String pspReference, int attempts, boolean outcomeUnknown, String lastError,
                          Instant completedAt) {

        static RefundResponse of(Refund r) {
            return new RefundResponse(r.id(), r.paymentId(), r.idempotencyKey(), r.status().name(),
                    MoneyDto.of(r.amount()), r.reason(), r.pspReference().orElse(null), r.attempts(),
                    r.outcomeUnknown(), r.lastError().orElse(null), r.completedAt().orElse(null));
        }
    }

    record UnresolvedResponse(int count, List<PaymentResponse> payments, List<RefundResponse> refunds) {
    }

    record MoneyDto(long amountMinor, String currency) {
        static MoneyDto of(com.tourledger.kernel.money.Money m) {
            return new MoneyDto(m.amountMinor(), m.currencyCode());
        }
    }
}
