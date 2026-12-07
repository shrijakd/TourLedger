package com.tourledger.notification.application.service;

import com.tourledger.messaging.idempotency.ProcessedEvents;
import com.tourledger.notification.application.port.in.ContactAdminUseCases;
import com.tourledger.notification.application.port.in.HandleBookingEventUseCase;
import com.tourledger.notification.application.port.in.NotificationQueries;
import com.tourledger.notification.application.port.out.ContactDirectory;
import com.tourledger.notification.application.port.out.NotificationRepository;
import com.tourledger.notification.domain.model.BookingNotice;
import com.tourledger.notification.domain.model.Notification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

@Service
public class NotificationService implements HandleBookingEventUseCase, NotificationQueries, ContactAdminUseCases {

    /** Consumer name in processed_event: one marker per (event, consumer). */
    public static final String CONSUMER = "notification-service";

    private final ProcessedEvents processedEvents;
    private final NotificationRepository notifications;
    private final ContactDirectory contacts;
    private final Clock clock;

    public NotificationService(ProcessedEvents processedEvents, NotificationRepository notifications,
                               ContactDirectory contacts, Clock clock) {
        this.processedEvents = processedEvents;
        this.notifications = notifications;
        this.contacts = contacts;
        this.clock = clock;
    }

    /**
     * ONE transaction: processed_event marker + notification row. A duplicate delivery hits the marker's primary
     * key and does nothing; a failure rolls both back, so the redelivery is processed from scratch.
     * The email is NOT sent here: sending is a non-transactional side effect, done later by the dispatcher.
     */
    @Override
    @Transactional
    public Outcome handle(BookingNotice notice) {
        if (!processedEvents.markProcessed(notice.eventId(), CONSUMER)) {
            return Outcome.DUPLICATE;
        }
        String recipient = contacts.emailOf(notice.customerId())
                .orElseThrow(() -> new UnknownRecipientException(notice.customerId()));
        notifications.insert(Notification.forBooking(notice, recipient, clock.instant()));
        return Outcome.CREATED;
    }

    @Override
    @Transactional(readOnly = true)
    public List<Notification> forBooking(UUID bookingId) {
        return notifications.findByBooking(bookingId);
    }

    @Override
    @Transactional
    public void upsertContact(String customerId, String email) {
        contacts.upsert(customerId, email);
    }
}
