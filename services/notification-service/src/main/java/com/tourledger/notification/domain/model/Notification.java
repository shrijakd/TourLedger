package com.tourledger.notification.domain.model;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A message to one customer about one booking event. Created PENDING by the event consumer, sent later by the
 * dispatcher. Its id is the idempotency key given to the email provider, so a re-sent notification (dispatcher
 * crashed after sending, before marking SENT) is deduplicated by the provider.
 */
public final class Notification {

    private final UUID id;
    private final UUID sourceEventId;
    private final UUID bookingId;
    private final String customerId;
    private final String recipient;
    private final NotificationType type;
    private final String subject;
    private final String body;
    private NotificationStatus status;
    private int attempts;
    private Instant nextAttemptAt;
    private String lastError;
    private final Instant createdAt;
    private Instant sentAt;

    public Notification(UUID id, UUID sourceEventId, UUID bookingId, String customerId, String recipient,
                        NotificationType type, String subject, String body, NotificationStatus status, int attempts,
                        Instant nextAttemptAt, String lastError, Instant createdAt, Instant sentAt) {
        this.id = Objects.requireNonNull(id);
        this.sourceEventId = Objects.requireNonNull(sourceEventId);
        this.bookingId = Objects.requireNonNull(bookingId);
        this.customerId = Objects.requireNonNull(customerId);
        this.recipient = Objects.requireNonNull(recipient);
        this.type = Objects.requireNonNull(type);
        this.subject = Objects.requireNonNull(subject);
        this.body = Objects.requireNonNull(body);
        this.status = Objects.requireNonNull(status);
        this.attempts = attempts;
        this.nextAttemptAt = Objects.requireNonNull(nextAttemptAt);
        this.lastError = lastError;
        this.createdAt = Objects.requireNonNull(createdAt);
        this.sentAt = sentAt;
    }

    public static Notification forBooking(BookingNotice notice, String recipient, Instant now) {
        String ref = notice.bookingId().toString().substring(0, 8).toUpperCase();
        String subject = switch (notice.type()) {
            case BOOKING_RECEIVED -> "We received your booking " + ref;
            case BOOKING_CONFIRMED -> "Your booking " + ref + " is confirmed";
            case BOOKING_FAILED -> "We could not complete your booking " + ref;
            case BOOKING_CANCELLED -> "Your booking " + ref + " was cancelled";
        };
        String body = switch (notice.type()) {
            case BOOKING_RECEIVED -> "We are reserving every service of your tour. You will hear from us shortly.";
            case BOOKING_CONFIRMED -> "All suppliers confirmed. Total: " + notice.detail() + ".";
            case BOOKING_FAILED -> "Not every service could be reserved, so nothing was booked and nothing is "
                    + "charged. Reason: " + notice.detail() + ".";
            case BOOKING_CANCELLED -> "Your cancellation is complete. " + notice.detail();
        };
        return new Notification(UUID.randomUUID(), notice.eventId(), notice.bookingId(), notice.customerId(),
                recipient, notice.type(), subject, body, NotificationStatus.PENDING, 0, now, null, now, null);
    }

    public void markSent(Instant now) {
        this.status = NotificationStatus.SENT;
        this.attempts++;
        this.sentAt = now;
        this.lastError = null;
    }

    /** A failed send is retried with backoff; after {@code maxAttempts} the notification is FAILED (alerted). */
    public void recordSendFailure(String error, Instant now, Duration backoff, int maxAttempts) {
        this.attempts++;
        this.lastError = error;
        if (attempts >= maxAttempts) {
            this.status = NotificationStatus.FAILED;
        } else {
            this.nextAttemptAt = now.plus(backoff);
        }
    }

    public UUID id() {
        return id;
    }

    public UUID sourceEventId() {
        return sourceEventId;
    }

    public UUID bookingId() {
        return bookingId;
    }

    public String customerId() {
        return customerId;
    }

    public String recipient() {
        return recipient;
    }

    public NotificationType type() {
        return type;
    }

    public String subject() {
        return subject;
    }

    public String body() {
        return body;
    }

    public NotificationStatus status() {
        return status;
    }

    public int attempts() {
        return attempts;
    }

    public Instant nextAttemptAt() {
        return nextAttemptAt;
    }

    public String lastError() {
        return lastError;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant sentAt() {
        return sentAt;
    }
}
