package com.tourledger.notification.domain.model;

/** One notification type per booking event the customer cares about. */
public enum NotificationType {
    BOOKING_RECEIVED,
    BOOKING_CONFIRMED,
    BOOKING_FAILED,
    BOOKING_CANCELLED
}
