package com.tourledger.booking.adapter.in.web;

import com.tourledger.booking.application.port.in.BookingQueries.BookingView;
import com.tourledger.booking.application.port.out.BookingRepository.BookingSummary;
import com.tourledger.booking.application.saga.SagaInstance;
import com.tourledger.booking.domain.model.Booking;
import com.tourledger.booking.domain.model.BookingLine;
import com.tourledger.booking.domain.model.CancellationPolicy;
import com.tourledger.booking.domain.model.CancellationQuote;
import com.tourledger.booking.domain.model.Ids.SegmentId;
import com.tourledger.booking.domain.model.LineRequest;
import com.tourledger.booking.domain.model.SupplierType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

final class BookingDtos {

    private BookingDtos() {
    }

    /** @param paymentMethodToken opaque PSP token, e.g. {@code tok_visa}; card data never reaches TourLedger */
    record CreateBookingRequest(@NotNull UUID tourId,
                                @NotBlank @Size(max = 64) String customerId,
                                @NotBlank @Size(max = 128) String paymentMethodToken,
                                @NotEmpty @Size(max = 50) List<@Valid LineRequestDto> lines) {
    }

    record LineRequestDto(@NotNull UUID segmentId,
                          @NotNull SupplierType supplierType,
                          @NotBlank @Size(max = 64) String supplierId,
                          @NotBlank @Size(max = 64) String productCode,
                          @NotNull LocalDate serviceDate,
                          @Positive @Max(1000) int quantity,
                          @NotNull @Valid MoneyDto unitCost,
                          @NotNull @Valid MoneyDto unitSellPrice,
                          @NotNull @Valid PolicyDto cancellationPolicy) {

        LineRequest toDomain() {
            return new LineRequest(new SegmentId(segmentId), supplierType, supplierId, productCode, serviceDate,
                    quantity, unitCost.toMoney(), unitSellPrice.toMoney(),
                    new CancellationPolicy(cancellationPolicy.freeCancellationWorkingDays(),
                            cancellationPolicy.penaltyPercentAfterDeadline()));
        }
    }

    record PolicyDto(@Min(0) @Max(365) int freeCancellationWorkingDays,
                     @Min(0) @Max(100) int penaltyPercentAfterDeadline) {
    }

    record BookingResponse(UUID id, UUID tourId, String customerId, String status, String failureReason,
                           MoneyDto totalSellPrice, MoneyDto totalCost, PaymentResponse payment, long version,
                           List<LineResponse> lines, CancellationResponse cancellation, SagaResponse saga) {

        static BookingResponse from(BookingView view) {
            Booking b = view.booking();
            return new BookingResponse(b.id().value(), b.tourId().value(), b.customerId().value(), b.status().name(),
                    b.failureReason().orElse(null), MoneyDto.from(b.totalSellPrice()), MoneyDto.from(b.totalCost()),
                    new PaymentResponse(b.payment().name(), b.paymentId().orElse(null),
                            b.paymentDeclineCode().orElse(null)),
                    b.version(), b.lines().stream().map(LineResponse::from).toList(),
                    CancellationResponse.from(b), view.saga() == null ? null : SagaResponse.from(view.saga()));
        }
    }

    /** @param reason free text from the customer, kept with the booking and sent in BookingCancelled */
    record CancelBookingRequest(@NotBlank @Size(max = 500) String reason) {
    }

    /** The quote fixed when the cancellation was requested, plus where the booking is now. */
    record CancellationResponse(UUID bookingId, String status, String paymentStatus, String reason,
                                CancellationQuoteResponse quote) {

        static CancellationResponse from(Booking b) {
            return b.cancellation().map(c -> new CancellationResponse(b.id().value(), b.status().name(),
                    b.payment().name(), c.reason(), CancellationQuoteResponse.from(c.quote()))).orElse(null);
        }
    }

    record BookingSummaryResponse(UUID id, UUID tourId, String status, String paymentStatus, MoneyDto totalSellPrice,
                                  Instant createdAt) {

        static BookingSummaryResponse from(BookingSummary s) {
            return new BookingSummaryResponse(s.bookingId().value(), s.tourId().value(), s.status().name(),
                    s.payment().name(), MoneyDto.from(s.totalSellPrice()), s.createdAt());
        }
    }

    record PaymentResponse(String status, UUID paymentId, String declineCode) {
    }

    record LineResponse(UUID id, UUID segmentId, String supplierCountry, String supplierType, String supplierId,
                        String productCode, LocalDate serviceDate, int quantity, MoneyDto unitCost,
                        MoneyDto unitSellPrice, String status, String holdReference, String supplierReference,
                        String rejectionReason) {

        static LineResponse from(BookingLine l) {
            return new LineResponse(l.id().value(), l.segmentId().value(), l.supplierCountry(), l.supplierType().name(),
                    l.supplierId(), l.productCode(), l.serviceDate(), l.quantity(), MoneyDto.from(l.unitCost()),
                    MoneyDto.from(l.unitSellPrice()), l.status().name(), l.holdReference(), l.supplierReference(),
                    l.rejectionReason());
        }
    }

    /** Exposed for transparency and demos: operators can see why a booking is still PENDING. */
    record SagaResponse(UUID sagaId, UUID bookingId, String status, int attempt, Instant nextAttemptAt,
                        Instant deadlineAt, String lastError, String compensationReason) {

        static SagaResponse from(SagaInstance s) {
            return new SagaResponse(s.sagaId(), s.bookingId().value(), s.status().name(), s.attempt(),
                    s.nextAttemptAt(), s.deadlineAt(), s.lastError(), s.compensationReason());
        }
    }

    record CancellationQuoteResponse(LocalDate cancellationDate, MoneyDto supplierPenalty, MoneyDto customerRefund,
                                     List<LinePenaltyResponse> lines) {

        static CancellationQuoteResponse from(CancellationQuote q) {
            return new CancellationQuoteResponse(q.cancellationDate(), MoneyDto.from(q.supplierPenalty()),
                    MoneyDto.from(q.customerRefund()),
                    q.lines().stream().map(l -> new LinePenaltyResponse(l.lineId().value(),
                            l.freeCancellationDeadline(), MoneyDto.from(l.penalty()))).toList());
        }
    }

    record LinePenaltyResponse(UUID lineId, LocalDate freeCancellationDeadline, MoneyDto penalty) {
    }
}
