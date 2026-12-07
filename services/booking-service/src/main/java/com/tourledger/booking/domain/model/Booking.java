package com.tourledger.booking.domain.model;

import com.tourledger.booking.domain.model.CancellationQuote.LinePenalty;
import com.tourledger.booking.domain.model.Ids.BookingId;
import com.tourledger.booking.domain.model.Ids.CustomerId;
import com.tourledger.booking.domain.model.Ids.LineId;
import com.tourledger.booking.domain.model.Ids.TourId;
import com.tourledger.kernel.calendar.WorkingDayCalendar;
import com.tourledger.kernel.money.Money;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Aggregate root: a booking reserves several suppliers together for one tour.
 *
 * <h2>The core invariant: no partial bookings</h2>
 * <ul>
 *   <li>{@link #confirm()} succeeds only when <em>every</em> line is CONFIRMED.</li>
 *   <li>{@link #fail(String)} succeeds only when <em>no</em> line may still hold supplier inventory
 *       (HOLD_REQUESTED / HELD / CONFIRMED), i.e. all side effects were compensated.</li>
 *   <li>Money follows the same rule (Phase 4): {@link #confirm()} needs the payment CAPTURED, and
 *       {@link #fail(String)} is refused while customer money may be with us (charge requested, captured,
 *       refund requested). A failed booking has either never taken money, been declined, or refunded it.</li>
 * </ul>
 * So the only reachable end states are "all confirmed" or "nothing held". The saga orchestrator drives the
 * transitions; the aggregate refuses any transition that would break the invariant, even if the saga has a bug.
 *
 * <p>Concurrency: the persistence adapter checks {@link #version()} in every UPDATE ({@code WHERE version = ?}), so two saga
 * workers updating the same booking concurrently cannot both win (optimistic locking).
 */
public final class Booking {

    /** Upper bound protecting the saga from pathological requests (a 3-week tour has ~60 supplier lines). */
    static final int MAX_LINES = 200;

    private final BookingId id;
    private final TourId tourId;
    private final CustomerId customerId;
    private final List<BookingLine> lines;
    private final String paymentMethodToken;
    private BookingStatus status;
    private String failureReason;
    private PaymentState payment;
    private UUID paymentId;
    private String paymentDeclineCode;
    private Cancellation cancellation;
    private final long version;

    private Booking(BookingId id, TourId tourId, CustomerId customerId, String paymentMethodToken,
                    List<BookingLine> lines, long version) {
        this.id = id;
        this.tourId = tourId;
        this.customerId = customerId;
        this.paymentMethodToken = paymentMethodToken;
        this.lines = lines;
        this.status = BookingStatus.PENDING;
        this.payment = PaymentState.NOT_REQUESTED;
        this.version = version;
    }

    /**
     * Factory for a new booking request. Validates every line against the tour itinerary.
     *
     * @param paymentMethodToken opaque PSP token (card data never enters TourLedger), charged once every line is held
     */
    public static Booking request(BookingId id, Tour tour, CustomerId customerId, String paymentMethodToken,
                                  List<LineRequest> requests) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(tour, "tour");
        Objects.requireNonNull(customerId, "customerId");
        if (paymentMethodToken == null || paymentMethodToken.isBlank()) {
            throw new DomainRuleViolation("a booking needs a payment method token");
        }
        if (requests == null || requests.isEmpty()) {
            throw new DomainRuleViolation("a booking needs at least one supplier line");
        }
        if (requests.size() > MAX_LINES) {
            throw new DomainRuleViolation("a booking may contain at most " + MAX_LINES + " lines");
        }

        List<BookingLine> lines = new ArrayList<>(requests.size());
        for (LineRequest r : requests) {
            CitySegment segment = tour.segment(r.segmentId()).orElseThrow(() ->
                    new DomainRuleViolation("segment %s is not part of tour %s".formatted(r.segmentId().value(), tour.code())));
            if (!segment.covers(r.serviceDate())) {
                throw new DomainRuleViolation("%s service on %s is outside segment %s (%s..%s)".formatted(
                        r.supplierType(), r.serviceDate(), segment.city(), segment.startDate(), segment.endDate()));
            }
            lines.add(new BookingLine(LineId.newId(), r, segment.countryCode()));
        }

        // One currency per booking for both cost and sell price: keeps totals, refunds and ledger postings exact.
        // Multi-currency supplier contracts would need explicit FX postings (out of scope, see ADR-0008).
        requireSingleCurrency(lines.stream().flatMap(l -> java.util.stream.Stream.of(l.sellPrice(), l.cost())).toList());

        return new Booking(id, tour.id(), customerId, paymentMethodToken, lines, 0);
    }

    /**
     * Rebuilds an aggregate from storage (no validation re-run: it was valid when stored).
     * {@code version} is the persisted version; the repository's UPDATE checks it (optimistic locking).
     */
    public static Booking rehydrate(BookingId id, TourId tourId, CustomerId customerId, BookingStatus status,
                                    String failureReason, String paymentMethodToken, PaymentState payment,
                                    UUID paymentId, String paymentDeclineCode, Cancellation cancellation,
                                    long version, List<BookingLine> lines) {
        Booking booking = new Booking(id, tourId, customerId, paymentMethodToken, new ArrayList<>(lines), version);
        booking.status = status;
        booking.failureReason = failureReason;
        booking.payment = payment;
        booking.paymentId = paymentId;
        booking.paymentDeclineCode = paymentDeclineCode;
        booking.cancellation = cancellation;
        return booking;
    }

    public List<BookingLine> linesIn(LineStatus status) {
        return lines.stream().filter(l -> l.status() == status).toList();
    }

    public boolean allLinesConfirmed() {
        return lines.stream().allMatch(l -> l.status() == LineStatus.CONFIRMED);
    }

    // ---------------------------------------------------------------- saga-driven transitions (forward path)

    public void markHoldRequested(LineId lineId) {
        requireStatus(BookingStatus.PENDING);
        line(lineId).markHoldRequested();
    }

    public void markHoldSucceeded(LineId lineId, String holdReference) {
        requireStatus(BookingStatus.PENDING);
        line(lineId).markHeld(holdReference);
    }

    /** The supplier definitively refused (sold out). A timeout must NOT be reported through this method. */
    public void markHoldRejected(LineId lineId, String reason) {
        requireStatus(BookingStatus.PENDING);
        line(lineId).markRejected(reason);
    }

    public void markLineConfirmed(LineId lineId, String supplierReference) {
        requireStatus(BookingStatus.PENDING);
        line(lineId).markConfirmed(supplierReference);
    }

    public void confirm() {
        if (!allLinesConfirmed()) {
            throw new DomainRuleViolation("booking %s cannot be confirmed: not every supplier line is confirmed".formatted(id));
        }
        if (payment != PaymentState.CAPTURED) {
            throw new DomainRuleViolation("booking %s cannot be confirmed: payment is %s".formatted(id, payment));
        }
        transitionTo(BookingStatus.CONFIRMED);
    }

    // ---------------------------------------------------------------- payment (driven by payment-service replies)

    /** Every line is held: time to take the customer's money (the saga sends ChargeCustomer). */
    public void requestCharge() {
        requireStatus(BookingStatus.PENDING);
        if (!allLinesHeld()) {
            throw new DomainRuleViolation("booking %s: charge only once every supplier line is held".formatted(id));
        }
        transitionPayment(PaymentState.CHARGE_REQUESTED);
    }

    /** @return false if this capture was already recorded (duplicate reply) */
    public boolean paymentCaptured(UUID capturedPaymentId) {
        Objects.requireNonNull(capturedPaymentId, "paymentId");
        if (payment == PaymentState.CAPTURED && capturedPaymentId.equals(paymentId)) {
            return false;
        }
        transitionPayment(PaymentState.CAPTURED);
        this.paymentId = capturedPaymentId;
        return true;
    }

    public void paymentDeclined(String declineCode) {
        transitionPayment(PaymentState.DECLINED);
        this.paymentDeclineCode = declineCode;
    }

    /** Compensation: the money must go back before the booking may fail. */
    public void requestRefund() {
        transitionPayment(PaymentState.REFUND_REQUESTED);
    }

    public void paymentRefunded() {
        transitionPayment(PaymentState.REFUNDED);
    }
    // ---------------------------------------------------------------- compensation path

    /** Compensation: the hold/confirmation was cancelled at the supplier. Allowed while failing or cancelling. */
    public void markLineReleased(LineId lineId) {
        if (status != BookingStatus.PENDING && status != BookingStatus.CANCELLING) {
            throw new DomainRuleViolation("lines can only be released while PENDING or CANCELLING, booking is " + status);
        }
        line(lineId).markReleased();
    }

    /** Lines the saga must release before the booking can be failed or cancelled. */
    public List<BookingLine> linesRequiringCompensation() {
        return lines.stream().filter(l -> l.status().mayHoldSupplierInventory()).toList();
    }

    public void fail(String reason) {
        List<BookingLine> outstanding = linesRequiringCompensation();
        if (!outstanding.isEmpty()) {
            throw new DomainRuleViolation("booking %s cannot fail yet: %d supplier line(s) still need compensation"
                    .formatted(id, outstanding.size()));
        }
        if (payment.mayHoldCustomerMoney()) {
            throw new DomainRuleViolation("booking %s cannot fail yet: customer payment is %s".formatted(id, payment));
        }
        transitionTo(BookingStatus.FAILED);
        this.failureReason = reason;
    }

    // ---------------------------------------------------------------- customer cancellation

    /**
     * The customer cancels a CONFIRMED booking. The quote is fixed now (penalties depend on the day) and kept with
     * the booking; the saga then refunds {@code quote.customerRefund()} and releases every supplier line.
     */
    public void requestCancellation(String reason, CancellationQuote quote) {
        requireStatus(BookingStatus.CONFIRMED);
        Objects.requireNonNull(quote, "quote");
        if (quote.lines().size() != lines.size()
                || !lines.stream().allMatch(l -> quote.lines().stream().anyMatch(p -> p.lineId().equals(l.id())))) {
            throw new DomainRuleViolation("cancellation quote does not cover the lines of booking " + id);
        }
        if (quote.customerRefund().compareTo(totalSellPrice()) > 0) {
            throw new DomainRuleViolation("cannot refund more than booking %s was paid".formatted(id));
        }
        Cancellation requested = new Cancellation(reason, quote);
        transitionTo(BookingStatus.CANCELLING);
        this.cancellation = requested;
    }

    /** True while the cancellation still owes the customer a refund the saga has not requested yet. */
    public boolean cancellationRefundDue() {
        return status == BookingStatus.CANCELLING && cancellation.customerRefund().isPositive()
                && payment == PaymentState.CAPTURED;
    }

    /**
     * Every line released and the refund (if any) done. A cancellation with a zero refund keeps the payment
     * CAPTURED: the whole amount went to supplier penalties.
     */
    public void completeCancellation() {
        if (!linesRequiringCompensation().isEmpty()) {
            throw new DomainRuleViolation("booking %s cannot be cancelled yet: supplier lines still active".formatted(id));
        }
        requireStatus(BookingStatus.CANCELLING);
        PaymentState settled = cancellation.customerRefund().isPositive() ? PaymentState.REFUNDED : PaymentState.CAPTURED;
        if (payment != settled) {
            throw new DomainRuleViolation("booking %s cannot be cancelled yet: payment is %s, expected %s"
                    .formatted(id, payment, settled));
        }
        transitionTo(BookingStatus.CANCELLED);
    }

    /** Price of cancelling on {@code cancellationDate}, line by line, using each supplier's working-day calendar. */
    public CancellationQuote quoteCancellation(LocalDate cancellationDate, WorkingCalendarProvider calendars) {
        Money zeroCost = Money.zero(lines.getFirst().cost().currency());
        List<LinePenalty> penalties = new ArrayList<>();
        Money totalPenalty = zeroCost;
        for (BookingLine line : lines) {
            WorkingDayCalendar calendar = calendars.forCountry(line.supplierCountry());
            LocalDate deadline = line.cancellationPolicy().deadline(line.serviceDate(), calendar);
            Money penalty = line.cancellationPolicy().penaltyFor(line.cost(), line.serviceDate(), cancellationDate, calendar);
            penalties.add(new LinePenalty(line.id(), deadline, penalty));
            totalPenalty = totalPenalty.plus(penalty);
        }
        Money refund = totalSellPrice().minus(totalPenalty);
        if (refund.isNegative()) {
            refund = zeroCost;
        }
        return new CancellationQuote(cancellationDate, List.copyOf(penalties), totalPenalty, refund);
    }

    /** Earliest free-cancellation deadline across all lines: after this day, cancelling costs money. */
    public LocalDate freeCancellationDeadline(WorkingCalendarProvider calendars) {
        return lines.stream()
                .map(l -> l.cancellationPolicy().deadline(l.serviceDate(), calendars.forCountry(l.supplierCountry())))
                .min(Comparator.naturalOrder())
                .orElseThrow();
    }

    // ---------------------------------------------------------------- queries

    public Money totalSellPrice() {
        return lines.stream().map(BookingLine::sellPrice).reduce(Money::plus).orElseThrow();
    }

    public Money totalCost() {
        return lines.stream().map(BookingLine::cost).reduce(Money::plus).orElseThrow();
    }

    public boolean allLinesHeld() {
        return lines.stream().allMatch(l -> l.status() == LineStatus.HELD);
    }

    public boolean anyLineRejected() {
        return lines.stream().anyMatch(l -> l.status() == LineStatus.REJECTED);
    }

    public Optional<BookingLine> findLine(LineId lineId) {
        return lines.stream().filter(l -> l.id().equals(lineId)).findFirst();
    }

    public BookingId id() {
        return id;
    }

    public TourId tourId() {
        return tourId;
    }

    public CustomerId customerId() {
        return customerId;
    }

    public List<BookingLine> lines() {
        return Collections.unmodifiableList(lines);
    }

    public BookingStatus status() {
        return status;
    }

    public Optional<String> failureReason() {
        return Optional.ofNullable(failureReason);
    }

    public String paymentMethodToken() {
        return paymentMethodToken;
    }

    public PaymentState payment() {
        return payment;
    }

    public Optional<UUID> paymentId() {
        return Optional.ofNullable(paymentId);
    }

    public Optional<String> paymentDeclineCode() {
        return Optional.ofNullable(paymentDeclineCode);
    }

    public Optional<Cancellation> cancellation() {
        return Optional.ofNullable(cancellation);
    }

    public long version() {
        return version;
    }

    // ---------------------------------------------------------------- internals

    private BookingLine line(LineId lineId) {
        return findLine(lineId).orElseThrow(() ->
                new DomainRuleViolation("line %s does not belong to booking %s".formatted(lineId.value(), id)));
    }

    private void requireStatus(BookingStatus expected) {
        if (status != expected) {
            throw new DomainRuleViolation("booking %s must be %s but is %s".formatted(id, expected, status));
        }
    }

    private void transitionPayment(PaymentState target) {
        if (!payment.canTransitionTo(target)) {
            throw new IllegalStateTransitionException("payment of booking " + id, payment, target);
        }
        this.payment = target;
    }

    private void transitionTo(BookingStatus target) {
        if (!status.canTransitionTo(target)) {
            throw new IllegalStateTransitionException("booking " + id, status, target);
        }
        this.status = target;
    }

    private static void requireSingleCurrency(List<Money> amounts) {
        long currencies = amounts.stream().map(Money::currency).distinct().count();
        if (currencies > 1) {
            throw new DomainRuleViolation("all prices and costs of a booking must share one currency");
        }
    }
}
