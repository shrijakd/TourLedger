package com.tourledger.booking.application.service;

import com.tourledger.booking.application.port.in.BookingQueries;
import com.tourledger.booking.application.port.in.CancelBookingUseCase;
import com.tourledger.booking.application.port.in.RequestBookingUseCase;
import com.tourledger.booking.application.port.out.BookingEventPublisher;
import com.tourledger.booking.application.port.out.BookingRepository;
import com.tourledger.booking.application.port.out.SagaRepository;
import com.tourledger.booking.application.port.out.TourRepository;
import com.tourledger.booking.application.saga.SagaInstance;
import com.tourledger.booking.application.saga.SagaSettings;
import com.tourledger.booking.application.saga.SagaStartRequested;
import com.tourledger.booking.application.port.out.BookingRepository.BookingSummary;
import com.tourledger.booking.domain.model.Booking;
import com.tourledger.booking.domain.model.BookingStatus;
import com.tourledger.booking.domain.model.CancellationQuote;
import com.tourledger.booking.domain.model.Ids.BookingId;
import com.tourledger.booking.domain.model.Ids.CustomerId;
import com.tourledger.booking.domain.model.Tour;
import com.tourledger.booking.domain.model.WorkingCalendarProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

@Service
public class BookingService implements RequestBookingUseCase, CancelBookingUseCase, BookingQueries {

    private static final Logger log = LoggerFactory.getLogger(BookingService.class);
    private static final int MAX_LIST = 100;

    private final BookingRepository bookings;
    private final TourRepository tours;
    private final SagaRepository sagas;
    private final WorkingCalendarProvider calendars;
    private final ApplicationEventPublisher events;
    private final BookingEventPublisher integrationEvents;
    private final TransactionTemplate tx;
    private final SagaSettings settings;
    private final Clock clock;

    public BookingService(BookingRepository bookings, TourRepository tours, SagaRepository sagas,
                          WorkingCalendarProvider calendars, ApplicationEventPublisher events,
                          BookingEventPublisher integrationEvents, TransactionTemplate tx,
                          SagaSettings settings, Clock clock) {
        this.bookings = bookings;
        this.tours = tours;
        this.sagas = sagas;
        this.calendars = calendars;
        this.events = events;
        this.integrationEvents = integrationEvents;
        this.tx = tx;
        this.settings = settings;
        this.clock = clock;
    }

    @Override
    public RequestBookingResult request(RequestBookingCommand cmd) {
        try {
            return tx.execute(status -> doRequest(cmd));
        } catch (DuplicateKeyException raceOnSameKey) {
            // Two identical requests arrived concurrently and the other one committed first: replay it.
            return tx.execute(status -> replay(cmd).orElseThrow(() -> raceOnSameKey));
        }
    }

    /**
     * ONE local transaction: booking (PENDING) + saga (STARTED) + outbox row (BookingRequested). Either all three
     * exist or none does. The saga is kicked off only AFTER commit (see SagaRunner), so it never acts on a booking
     * that could still roll back.
     */
    private RequestBookingResult doRequest(RequestBookingCommand cmd) {
        Optional<RequestBookingResult> replayed = replay(cmd);
        if (replayed.isPresent()) {
            return replayed.get();
        }
        Tour tour = tours.find(cmd.tourId()).orElseThrow(() -> new NotFoundException("tour " + cmd.tourId().value()));
        Booking booking = Booking.request(BookingId.newId(), tour, cmd.customerId(), cmd.paymentMethodToken(),
                cmd.lines());
        String key = cmd.idempotencyKey();
        bookings.insert(booking, key, key == null ? null : cmd.fingerprint());

        SagaInstance saga = SagaInstance.start(booking.id(), clock.instant(), settings.lease(), settings.timeout());
        sagas.insert(saga);
        integrationEvents.bookingRequested(booking, saga);
        events.publishEvent(new SagaStartRequested(saga.sagaId()));
        return new RequestBookingResult(booking.id(), false);
    }

    private Optional<RequestBookingResult> replay(RequestBookingCommand cmd) {
        if (cmd.idempotencyKey() == null) {
            return Optional.empty();
        }
        return bookings.findByRequestKey(cmd.idempotencyKey()).map(stored -> {
            if (!stored.requestHash().equals(cmd.fingerprint())) {
                throw new IdempotencyKeyReuseException(cmd.idempotencyKey());
            }
            return new RequestBookingResult(stored.bookingId(), true);
        });
    }

    @Override
    public Optional<BookingView> get(BookingId id) {
        return tx.execute(status -> bookings.find(id)
                .map(b -> new BookingView(b, sagas.findByBooking(id).orElse(null))));
    }

    @Override
    public CancellationQuote quoteCancellation(BookingId id, LocalDate date) {
        Booking booking = tx.execute(status -> bookings.find(id))
                .orElseThrow(() -> new NotFoundException("booking " + id));
        return booking.quoteCancellation(date, calendars);
    }

    // ------------------------------------------------------------------ customer cancellation

    @Override
    public CancellationResult cancel(BookingId id, String reason) {
        try {
            return tx.execute(status -> doCancel(id, reason));
        } catch (OptimisticLockingFailureException concurrentCancel) {
            // Two cancellations raced (double click, client retry): the loser sees CANCELLING and replays.
            return tx.execute(status -> doCancel(id, reason));
        }
    }

    /**
     * ONE transaction: quote fixed for today (UTC) + booking CANCELLING + saga reopened. The saga runs after commit;
     * the poller resumes it if this instance dies first.
     */
    private CancellationResult doCancel(BookingId id, String reason) {
        Booking booking = bookings.find(id).orElseThrow(() -> new NotFoundException("booking " + id.value()));
        if (booking.status() == BookingStatus.CANCELLING || booking.status() == BookingStatus.CANCELLED) {
            return new CancellationResult(booking, true);
        }
        if (booking.status() != BookingStatus.CONFIRMED) {
            throw new ConflictException("booking %s is %s; only CONFIRMED bookings can be cancelled"
                    .formatted(id.value(), booking.status()));
        }
        SagaInstance saga = sagas.findByBooking(id)
                .orElseThrow(() -> new IllegalStateException("no saga for booking " + id.value()));
        Instant now = clock.instant();
        CancellationQuote quote = booking.quoteCancellation(LocalDate.ofInstant(now, ZoneOffset.UTC), calendars);
        booking.requestCancellation(reason, quote);
        bookings.update(booking);
        saga.startCancellation(reason, now, settings.lease());
        sagas.update(saga);
        events.publishEvent(new SagaStartRequested(saga.sagaId()));
        log.info("booking {} cancellation requested: penalty {}, refund {}", id.value(), quote.supplierPenalty(),
                quote.customerRefund());
        return new CancellationResult(bookings.find(id).orElseThrow(), false);
    }

    @Override
    public List<BookingSummary> listForCustomer(CustomerId customerId, int limit) {
        return tx.execute(status -> bookings.findByCustomer(customerId, Math.clamp(limit, 1, MAX_LIST)));
    }
}
