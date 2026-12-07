package com.tourledger.booking.domain.model;

import com.tourledger.booking.domain.model.Ids.BookingId;
import com.tourledger.booking.domain.model.Ids.CustomerId;
import com.tourledger.booking.domain.model.Ids.SegmentId;
import com.tourledger.kernel.money.Money;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.tourledger.booking.domain.model.BookingFixtures.CALENDARS;
import static com.tourledger.booking.domain.model.BookingFixtures.TOUR;
import static com.tourledger.booking.domain.model.BookingFixtures.coachParis;
import static com.tourledger.booking.domain.model.BookingFixtures.guideBrussels;
import static com.tourledger.booking.domain.model.BookingFixtures.hotelParis;
import static com.tourledger.booking.domain.model.BookingFixtures.newBooking;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BookingTest {

    @Nested
    class Creation {

        @Test
        void startsPendingWithAllLinesPendingAndCorrectTotals() {
            Booking booking = newBooking();

            assertThat(booking.status()).isEqualTo(BookingStatus.PENDING);
            assertThat(booking.lines()).extracting(BookingLine::status).containsOnly(LineStatus.PENDING);
            assertThat(booking.totalCost()).isEqualTo(Money.of("3050.00", "EUR"));      // 2000 + 800 + 250
            assertThat(booking.totalSellPrice()).isEqualTo(Money.of("3900.00", "EUR")); // 2600 + 1000 + 300
            assertThat(booking.lines()).extracting(BookingLine::supplierCountry).containsExactly("FR", "FR", "BE");
        }

        @Test
        void rejectsLineForSegmentNotInTour() {
            LineRequest foreign = new LineRequest(SegmentId.newId(), SupplierType.HOTEL, "H", "P",
                    BookingFixtures.MON_3_MAY, 1, Money.of("1", "EUR"), Money.of("1", "EUR"), CancellationPolicy.nonRefundable());

            assertThatThrownBy(() -> Booking.request(BookingId.newId(), TOUR, new CustomerId("c"), "tok_visa", List.of(foreign)))
                    .isInstanceOf(DomainRuleViolation.class).hasMessageContaining("not part of tour");
        }

        @Test
        void rejectsServiceDateOutsideItsSegment() {
            LineRequest guideInParisOnBrusselsDay = new LineRequest(BookingFixtures.PARIS, SupplierType.GUIDE, "G", "P",
                    BookingFixtures.FRI_7_MAY, 1, Money.of("1", "EUR"), Money.of("1", "EUR"), CancellationPolicy.nonRefundable());

            assertThatThrownBy(() -> Booking.request(BookingId.newId(), TOUR, new CustomerId("c"), "tok_visa", List.of(guideInParisOnBrusselsDay)))
                    .isInstanceOf(DomainRuleViolation.class).hasMessageContaining("outside segment Paris");
        }

        @Test
        void rejectsMixedCurrencies() {
            LineRequest chf = new LineRequest(BookingFixtures.PARIS, SupplierType.ENTRANCE, "LOUVRE", "ADULT",
                    BookingFixtures.TUE_4_MAY, 20, Money.of("20", "CHF"), Money.of("25", "CHF"), CancellationPolicy.nonRefundable());

            assertThatThrownBy(() -> Booking.request(BookingId.newId(), TOUR, new CustomerId("c"), "tok_visa", List.of(hotelParis(), chf)))
                    .isInstanceOf(DomainRuleViolation.class).hasMessageContaining("currency");
        }

        @Test
        void rejectsEmptyBooking() {
            assertThatThrownBy(() -> Booking.request(BookingId.newId(), TOUR, new CustomerId("c"), "tok_visa", List.of()))
                    .isInstanceOf(DomainRuleViolation.class);
        }
    }

    @Nested
    class HappyPath {

        @Test
        void allLinesHeldThenConfirmedConfirmsTheBooking() {
            Booking booking = newBooking();

            booking.lines().forEach(l -> booking.markHoldRequested(l.id()));
            booking.lines().forEach(l -> booking.markHoldSucceeded(l.id(), "HOLD-" + l.supplierId()));
            assertThat(booking.allLinesHeld()).isTrue();
            booking.requestCharge();
            booking.paymentCaptured(UUID.randomUUID());

            booking.lines().forEach(l -> booking.markLineConfirmed(l.id(), "CONF-" + l.supplierId()));
            booking.confirm();

            assertThat(booking.status()).isEqualTo(BookingStatus.CONFIRMED);
            assertThat(booking.lines()).extracting(BookingLine::supplierReference)
                    .containsExactly("CONF-HTL-PAR-001", "CONF-BUS-FR-42", "CONF-GDE-BRU-7");
        }

        @Test
        void cannotConfirmWhileAnyLineIsNotConfirmed() {
            Booking booking = newBooking();
            BookingLine first = booking.lines().getFirst();
            booking.markHoldRequested(first.id());
            booking.markHoldSucceeded(first.id(), "H1");
            booking.markLineConfirmed(first.id(), "C1");

            assertThatThrownBy(booking::confirm)
                    .isInstanceOf(DomainRuleViolation.class)
                    .hasMessageContaining("not every supplier line is confirmed");
            assertThat(booking.status()).isEqualTo(BookingStatus.PENDING);
        }

        @Test
        void cannotConfirmALineThatWasNeverHeld() {
            Booking booking = newBooking();
            var lineId = booking.lines().getFirst().id();

            assertThatThrownBy(() -> booking.markLineConfirmed(lineId, "C1"))
                    .isInstanceOf(IllegalStateTransitionException.class)
                    .hasMessageContaining("PENDING to CONFIRMED");
        }
    }

    @Nested
    class NoPartialBookings {

        @Test
        void bookingCannotFailWhileATimedOutHoldIsUncompensated() {
            Booking booking = newBooking();
            BookingLine hotel = booking.lines().get(0);
            BookingLine coach = booking.lines().get(1);

            booking.markHoldRequested(hotel.id());          // call timed out: outcome unknown
            booking.markHoldRequested(coach.id());
            booking.markHoldRejected(coach.id(), "SOLD_OUT"); // definitive no

            assertThat(booking.linesRequiringCompensation()).extracting(BookingLine::id).containsExactly(hotel.id());
            assertThatThrownBy(() -> booking.fail("coach sold out"))
                    .isInstanceOf(DomainRuleViolation.class)
                    .hasMessageContaining("still need compensation");

            booking.markLineReleased(hotel.id());             // compensation: release, idempotent at supplier
            booking.fail("coach sold out");

            assertThat(booking.status()).isEqualTo(BookingStatus.FAILED);
            assertThat(booking.failureReason()).contains("coach sold out");
        }

        @Test
        void confirmedLinesMustAlsoBeReleasedBeforeFailing() {
            Booking booking = newBooking();
            BookingLine hotel = booking.lines().getFirst();
            booking.markHoldRequested(hotel.id());
            booking.markHoldSucceeded(hotel.id(), "H");
            booking.markLineConfirmed(hotel.id(), "C");

            assertThatThrownBy(() -> booking.fail("payment declined")).isInstanceOf(DomainRuleViolation.class);

            booking.markLineReleased(hotel.id());
            booking.fail("payment declined");
            assertThat(booking.status()).isEqualTo(BookingStatus.FAILED);
        }

        @Test
        void failedBookingIsTerminal() {
            Booking booking = newBooking();
            booking.fail("validation");
            var lineId = booking.lines().getFirst().id();

            assertThatThrownBy(() -> booking.markHoldRequested(lineId)).isInstanceOf(DomainRuleViolation.class);
            assertThatThrownBy(booking::confirm).isInstanceOf(DomainRuleViolation.class);
        }
    }

    @Nested
    class Payment {

        @Test
        void chargeIsRequestedOnlyOnceEveryLineIsHeld() {
            Booking booking = newBooking();
            BookingLine first = booking.lines().getFirst();
            booking.markHoldRequested(first.id());
            booking.markHoldSucceeded(first.id(), "H");

            assertThatThrownBy(booking::requestCharge).isInstanceOf(DomainRuleViolation.class)
                    .hasMessageContaining("every supplier line is held");
            assertThat(booking.payment()).isEqualTo(PaymentState.NOT_REQUESTED);
        }

        @Test
        void unpaidBookingCannotBeConfirmedEvenWithEveryLineConfirmed() {
            Booking booking = allHeld();
            booking.requestCharge();
            booking.lines().forEach(l -> booking.markLineConfirmed(l.id(), "C"));

            assertThatThrownBy(booking::confirm).isInstanceOf(DomainRuleViolation.class)
                    .hasMessageContaining("payment is CHARGE_REQUESTED");
        }

        @Test
        void bookingCannotFailWhileCustomerMoneyMayBeWithUs() {
            Booking booking = allHeld();
            booking.requestCharge();
            booking.lines().forEach(l -> booking.markLineReleased(l.id()));   // inventory is back, money is not
            // charge sent, answer unknown: the money twin of a timed-out hold
            assertThatThrownBy(() -> booking.fail("x")).hasMessageContaining("customer payment is CHARGE_REQUESTED");

            booking.paymentCaptured(UUID.randomUUID());
            assertThatThrownBy(() -> booking.fail("x")).hasMessageContaining("customer payment is CAPTURED");

            booking.requestRefund();
            assertThatThrownBy(() -> booking.fail("x")).hasMessageContaining("customer payment is REFUND_REQUESTED");

            booking.paymentRefunded();
            booking.fail("SUPPLIER_CONFIRM_REFUSED");
            assertThat(booking.status()).isEqualTo(BookingStatus.FAILED);
        }

        @Test
        void declinedPaymentLetsTheBookingFailOnceHoldsAreReleased() {
            Booking booking = allHeld();
            booking.requestCharge();
            booking.paymentDeclined("INSUFFICIENT_FUNDS");
            booking.lines().forEach(l -> booking.markLineReleased(l.id()));

            booking.fail("PAYMENT_DECLINED");

            assertThat(booking.status()).isEqualTo(BookingStatus.FAILED);
            assertThat(booking.paymentDeclineCode()).contains("INSUFFICIENT_FUNDS");
        }

        @Test
        void duplicateCaptureIsIgnoredButASecondPaymentIsRefused() {
            Booking booking = allHeld();
            booking.requestCharge();
            UUID paymentId = UUID.randomUUID();

            assertThat(booking.paymentCaptured(paymentId)).isTrue();
            assertThat(booking.paymentCaptured(paymentId)).isFalse();      // redelivered reply
            assertThatThrownBy(() -> booking.paymentCaptured(UUID.randomUUID()))
                    .isInstanceOf(IllegalStateTransitionException.class);
            assertThat(booking.paymentId()).contains(paymentId);
        }

        private Booking allHeld() {
            Booking booking = newBooking();
            booking.lines().forEach(l -> {
                booking.markHoldRequested(l.id());
                booking.markHoldSucceeded(l.id(), "H");
            });
            return booking;
        }
    }

    @Nested
    class Cancellation {

        @Test
        void freeCancellationDeadlineIsTheEarliestLineDeadlineInWorkingDays() {
            // Hotel: Mon 3 May minus 3 working days in FR -> Fri 30 (1), Thu 29 holiday, Wed 28 (2), Tue 27 (3)
            assertThat(newBooking().freeCancellationDeadline(CALENDARS)).isEqualTo(LocalDate.of(2027, 4, 27));
        }

        @Test
        void quoteAppliesEachSuppliersOwnCalendarAndPolicy() {
            CancellationQuote quote = newBooking().quoteCancellation(LocalDate.of(2027, 4, 28), CALENDARS);

            assertThat(quote.lines()).extracting(CancellationQuote.LinePenalty::freeCancellationDeadline)
                    .containsExactly(
                            LocalDate.of(2027, 4, 27),  // hotel FR
                            LocalDate.of(2027, 5, 3),   // coach FR: Tue 4 May minus 1 working day
                            LocalDate.of(2027, 5, 4));  // guide BE: Fri 7 May, Thu 6 Ascension skipped -> Wed 5, Tue 4
            assertThat(quote.lines()).extracting(CancellationQuote.LinePenalty::penalty)
                    .containsExactly(Money.of("1000.00", "EUR"), Money.zero("EUR"), Money.zero("EUR"));
            assertThat(quote.supplierPenalty()).isEqualTo(Money.of("1000.00", "EUR"));
            assertThat(quote.customerRefund()).isEqualTo(Money.of("2900.00", "EUR"));
        }

        @Test
        void cancellationRefundsThenReleasesEveryLineBeforeCancelled() {
            Booking booking = confirmedBooking();
            CancellationQuote quote = booking.quoteCancellation(LocalDate.of(2027, 4, 28), CALENDARS);

            booking.requestCancellation("change of plans", quote);
            assertThat(booking.status()).isEqualTo(BookingStatus.CANCELLING);
            assertThat(booking.cancellation()).get().extracting(com.tourledger.booking.domain.model.Cancellation::customerRefund)
                    .isEqualTo(Money.of("2900.00", "EUR"));
            assertThat(booking.cancellationRefundDue()).isTrue();
            assertThatThrownBy(booking::completeCancellation).isInstanceOf(DomainRuleViolation.class);

            booking.lines().forEach(l -> booking.markLineReleased(l.id()));
            assertThatThrownBy(booking::completeCancellation)        // released, but the money is not back yet
                    .isInstanceOf(DomainRuleViolation.class).hasMessageContaining("payment is CAPTURED");

            booking.requestRefund();
            assertThat(booking.cancellationRefundDue()).isFalse();
            booking.paymentRefunded();
            booking.completeCancellation();
            assertThat(booking.status()).isEqualTo(BookingStatus.CANCELLED);
        }

        @Test
        void cancellationWithZeroRefundKeepsThePaymentCaptured() {
            Booking booking = confirmedBooking();
            Money eur0 = Money.zero("EUR");
            CancellationQuote allPenalty = new CancellationQuote(LocalDate.of(2027, 5, 3),
                    booking.lines().stream().map(l -> new CancellationQuote.LinePenalty(l.id(), LocalDate.of(2027, 4, 1),
                            l.cost())).toList(), booking.totalCost(), eur0);

            booking.requestCancellation("no show", allPenalty);
            assertThat(booking.cancellationRefundDue()).isFalse();
            booking.lines().forEach(l -> booking.markLineReleased(l.id()));
            booking.completeCancellation();

            assertThat(booking.status()).isEqualTo(BookingStatus.CANCELLED);
            assertThat(booking.payment()).isEqualTo(PaymentState.CAPTURED);
        }

        @Test
        void quoteMustCoverEveryLineAndNeverRefundMoreThanPaid() {
            Booking booking = confirmedBooking();
            CancellationQuote quote = booking.quoteCancellation(LocalDate.of(2027, 4, 1), CALENDARS);
            CancellationQuote partial = new CancellationQuote(quote.cancellationDate(), quote.lines().subList(0, 1),
                    quote.supplierPenalty(), quote.customerRefund());
            CancellationQuote tooGenerous = new CancellationQuote(quote.cancellationDate(), quote.lines(),
                    quote.supplierPenalty(), Money.of("5000.00", "EUR"));

            assertThatThrownBy(() -> booking.requestCancellation("x", partial)).isInstanceOf(DomainRuleViolation.class);
            assertThatThrownBy(() -> booking.requestCancellation("x", tooGenerous)).isInstanceOf(DomainRuleViolation.class);
            assertThatThrownBy(() -> booking.requestCancellation(" ", quote)).isInstanceOf(DomainRuleViolation.class);
            assertThat(booking.status()).isEqualTo(BookingStatus.CONFIRMED);
        }

        @Test
        void pendingBookingCannotBeCancelledItFailsInstead() {
            Booking booking = newBooking();
            CancellationQuote quote = booking.quoteCancellation(LocalDate.of(2027, 4, 1), CALENDARS);
            assertThatThrownBy(() -> booking.requestCancellation("x", quote))
                    .isInstanceOf(DomainRuleViolation.class);
        }

        private Booking confirmedBooking() {
            Booking booking = Booking.request(BookingId.newId(), TOUR, new CustomerId("agency-42"), "tok_visa",
                    List.of(hotelParis(), coachParis(), guideBrussels()));
            booking.lines().forEach(l -> {
                booking.markHoldRequested(l.id());
                booking.markHoldSucceeded(l.id(), "H");
            });
            booking.requestCharge();
            booking.paymentCaptured(UUID.randomUUID());
            booking.lines().forEach(l -> booking.markLineConfirmed(l.id(), "C"));
            booking.confirm();
            return booking;
        }
    }
}
