package com.tourledger.booking.adapter.in.web;

import com.tourledger.booking.adapter.in.web.BookingDtos.BookingResponse;
import com.tourledger.booking.adapter.in.web.BookingDtos.BookingSummaryResponse;
import com.tourledger.booking.adapter.in.web.BookingDtos.CancelBookingRequest;
import com.tourledger.booking.adapter.in.web.BookingDtos.CancellationQuoteResponse;
import com.tourledger.booking.adapter.in.web.BookingDtos.CancellationResponse;
import com.tourledger.booking.adapter.in.web.BookingDtos.CreateBookingRequest;
import com.tourledger.booking.adapter.in.web.BookingDtos.LineRequestDto;
import com.tourledger.booking.application.port.in.BookingQueries;
import com.tourledger.booking.application.port.in.BookingQueries.BookingView;
import com.tourledger.booking.application.port.in.CancelBookingUseCase;
import com.tourledger.booking.application.port.in.CancelBookingUseCase.CancellationResult;
import com.tourledger.booking.application.port.in.RequestBookingUseCase;
import com.tourledger.booking.application.port.in.RequestBookingUseCase.RequestBookingCommand;
import com.tourledger.booking.application.port.in.RequestBookingUseCase.RequestBookingResult;
import com.tourledger.booking.application.service.NotFoundException;
import com.tourledger.booking.domain.model.Ids.BookingId;
import com.tourledger.booking.domain.model.Ids.CustomerId;
import com.tourledger.booking.domain.model.Ids.TourId;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Bookings API. Ownership (Phase 5): behind the gateway every request carries the caller's identity
 * ({@link Caller}); a customer only sees and changes their own bookings. Someone else's booking answers 404, not
 * 403, so ids cannot be probed.
 */
@RestController
@Validated
@RequestMapping("/api/v1/bookings")
@Tag(name = "Bookings", description = "Book a tour; suppliers are held and confirmed by an asynchronous saga")
class BookingController {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String REPLAYED = "Idempotent-Replayed";

    private final RequestBookingUseCase requestBooking;
    private final CancelBookingUseCase cancelBooking;
    private final BookingQueries queries;

    BookingController(RequestBookingUseCase requestBooking, CancelBookingUseCase cancelBooking,
                      BookingQueries queries) {
        this.requestBooking = requestBooking;
        this.cancelBooking = cancelBooking;
        this.queries = queries;
    }

    /**
     * 202 Accepted, not 201: the booking exists (PENDING) but its outcome is decided asynchronously by the saga.
     * The client polls the Location (or, from Phase 3, listens to booking events).
     */
    @PostMapping
    @Operation(summary = "Request a booking",
            description = "Returns 202 with the booking id once booking + saga are durable. Send an Idempotency-Key to "
                    + "make client retries safe: the same key and body return the same booking "
                    + "(header Idempotent-Replayed: true); the same key with a different body is rejected with 422. "
                    + "A customer token may only book for its own customerId (403 otherwise).")
    ResponseEntity<Map<String, Object>> request(
            @Parameter(hidden = true) Caller caller,
            @Parameter(description = "Client-generated unique key, e.g. a UUID")
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false)
            @Pattern(regexp = "[A-Za-z0-9_\\-:.]{8,128}") String idempotencyKey,
            @Valid @RequestBody CreateBookingRequest body) {
        if (!caller.mayAccess(new CustomerId(body.customerId()))) {
            throw new ForbiddenException("you may only book for customer " + caller.customerId());
        }
        RequestBookingResult result = requestBooking.request(new RequestBookingCommand(idempotencyKey,
                new TourId(body.tourId()), new CustomerId(body.customerId()), body.paymentMethodToken(),
                body.lines().stream().map(LineRequestDto::toDomain).toList()));

        UUID id = result.bookingId().value();
        var location = ServletUriComponentsBuilder.fromCurrentRequest().path("/{id}").buildAndExpand(id).toUri();
        var response = ResponseEntity.accepted().location(location);
        if (result.replayed()) {
            response.header(REPLAYED, "true");
        }
        return response.body(Map.of("bookingId", id, "status", "PENDING"));
    }

    @GetMapping
    @Operation(summary = "List a customer's bookings, newest first",
            description = "A customer token lists its own bookings; ops (or an internal call) passes customerId.")
    List<BookingSummaryResponse> list(@Parameter(hidden = true) Caller caller,
                                      @RequestParam(required = false) String customerId,
                                      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        String owner = caller.isCustomer() ? caller.customerId() : customerId;
        if (owner == null || owner.isBlank()) {
            throw new IllegalArgumentException("customerId is required");
        }
        return queries.listForCustomer(new CustomerId(owner), limit).stream().map(BookingSummaryResponse::from).toList();
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get a booking with its lines and saga progress")
    BookingResponse get(@Parameter(hidden = true) Caller caller, @PathVariable UUID id) {
        return BookingResponse.from(owned(caller, id));
    }

    @GetMapping("/{id}/cancellation-quote")
    @Operation(summary = "What cancelling on a given date would cost",
            description = "Penalties per line, computed on each supplier's working-day calendar (weekends + holidays).")
    CancellationQuoteResponse quote(@Parameter(hidden = true) Caller caller, @PathVariable UUID id,
                                    @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        owned(caller, id);
        return CancellationQuoteResponse.from(queries.quoteCancellation(new BookingId(id), date));
    }

    /**
     * 202: the quote is fixed now, the refund and the supplier releases happen asynchronously (saga CANCELLING).
     * Idempotent: cancelling again returns the stored cancellation with Idempotent-Replayed: true.
     */
    @PostMapping("/{id}/cancellation")
    @Operation(summary = "Cancel a confirmed booking",
            description = "Fixes today's cancellation quote (UTC), refunds the customer the sell price minus supplier "
                    + "penalties and releases every supplier line. 409 if the booking is not CONFIRMED.")
    ResponseEntity<CancellationResponse> cancel(@Parameter(hidden = true) Caller caller, @PathVariable UUID id,
                                                @Valid @RequestBody CancelBookingRequest body) {
        owned(caller, id);
        CancellationResult result = cancelBooking.cancel(new BookingId(id), body.reason());
        var location = ServletUriComponentsBuilder.fromCurrentContextPath().path("/api/v1/bookings/{id}")
                .buildAndExpand(id).toUri();
        var response = ResponseEntity.accepted().location(location);
        if (result.replayed()) {
            response.header(REPLAYED, "true");
        }
        return response.body(CancellationResponse.from(result.booking()));
    }

    private BookingView owned(Caller caller, UUID id) {
        return queries.get(new BookingId(id))
                .filter(view -> caller.mayAccess(view.booking().customerId()))
                .orElseThrow(() -> new NotFoundException("booking " + id));
    }
}
