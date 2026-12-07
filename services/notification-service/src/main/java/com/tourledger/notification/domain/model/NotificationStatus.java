package com.tourledger.notification.domain.model;

public enum NotificationStatus {
    /** Waiting for the dispatcher (or for a retry after a failed send). */
    PENDING,
    SENT,
    /** Gave up after the maximum number of send attempts. */
    FAILED
}
