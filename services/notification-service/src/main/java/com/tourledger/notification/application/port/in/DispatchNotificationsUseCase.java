package com.tourledger.notification.application.port.in;

public interface DispatchNotificationsUseCase {

    /** Sends due PENDING notifications. @return how many were attempted */
    int dispatchDue();
}
