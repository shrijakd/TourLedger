package com.tourledger.payment.adapter.in.web;

import com.tourledger.payment.adapter.in.web.PaymentDtos.PaymentResponse;
import com.tourledger.payment.adapter.in.web.PaymentDtos.RefundResponse;
import com.tourledger.payment.adapter.in.web.PaymentDtos.UnresolvedResponse;
import com.tourledger.payment.application.port.in.PaymentQueries;
import com.tourledger.payment.application.port.in.PaymentQueries.SettlementReport;
import com.tourledger.payment.application.service.NotFoundException;
import com.tourledger.payment.domain.model.Payment;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Payments", description = "Charges and refunds made for booking sagas")
class PaymentController {

    private final PaymentQueries queries;

    PaymentController(PaymentQueries queries) {
        this.queries = queries;
    }

    @GetMapping("/payments/{id}")
    PaymentResponse get(@PathVariable UUID id) {
        return response(queries.payment(id).orElseThrow(() -> new NotFoundException("payment " + id + " not found")));
    }

    @GetMapping("/payments")
    List<PaymentResponse> ofBooking(@RequestParam UUID bookingId) {
        return queries.paymentsOfBooking(bookingId).stream().map(this::response).toList();
    }

    @GetMapping("/payments/unresolved")
    @Operation(summary = "Charges and refunds still PENDING after olderThan (ISO-8601 duration, default PT1M): "
            + "the outcome is unknown and the recovery poller keeps asking the PSP. Alert when count > 0.")
    UnresolvedResponse unresolved(@RequestParam(defaultValue = "PT1M") Duration olderThan) {
        var unresolved = queries.unresolved(olderThan);
        List<PaymentResponse> payments = unresolved.payments().stream().map(p -> PaymentResponse.of(p, List.of())).toList();
        List<RefundResponse> refunds = unresolved.refunds().stream().map(RefundResponse::of).toList();
        return new UnresolvedResponse(payments.size() + refunds.size(), payments, refunds);
    }

    @GetMapping("/reports/settlements")
    @Operation(summary = "Every charge captured and refund completed on a UTC business date, with PSP references. "
            + "ledger-service reconciles its journal against this report.")
    SettlementReport settlements(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return queries.settlementReport(date);
    }

    private PaymentResponse response(Payment p) {
        return PaymentResponse.of(p, queries.refundsOfPayment(p.id()));
    }
}
