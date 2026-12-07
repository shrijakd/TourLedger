package com.tourledger.notification.application.port.out;

import com.tourledger.notification.domain.model.Notification;

/**
 * Email/SMS provider. Implementations pass {@code notification.id()} as the provider's idempotency key, so a
 * notification sent twice (crash after send, before "SENT" is stored) reaches the customer once.
 *
 * @throws RuntimeException if the provider did not accept the message (retried with backoff)
 */
public interface NotificationSender {

    void send(Notification notification);
}
