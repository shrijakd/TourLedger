package com.tourledger.notification.application.port.in;

import com.tourledger.notification.domain.model.Notification;

import java.util.List;
import java.util.UUID;

public interface NotificationQueries {

    List<Notification> forBooking(UUID bookingId);
}
