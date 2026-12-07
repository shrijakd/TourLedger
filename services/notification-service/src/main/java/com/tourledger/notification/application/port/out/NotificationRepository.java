package com.tourledger.notification.application.port.out;

import com.tourledger.notification.domain.model.Notification;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface NotificationRepository {

    void insert(Notification notification);

    void update(Notification notification);

    List<Notification> findByBooking(UUID bookingId);

    /**
     * Leases up to {@code limit} due PENDING notifications (FOR UPDATE SKIP LOCKED + next_attempt_at = leaseUntil),
     * so several instances never send the same notification at the same time.
     */
    List<Notification> claimDue(Instant now, Instant leaseUntil, int limit);
}
