package com.tourledger.notification.adapter.out.email;

import com.tourledger.notification.application.port.out.NotificationSender;
import com.tourledger.notification.domain.model.Notification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Default transport for running without any mail server: logs what would be sent. Switch to {@link SmtpEmailSender}
 * with {@code tourledger.notification.email.transport=smtp}.
 */
@Component
@ConditionalOnProperty(name = "tourledger.notification.email.transport", havingValue = "log", matchIfMissing = true)
class LoggingEmailSender implements NotificationSender {

    private static final Logger log = LoggerFactory.getLogger(LoggingEmailSender.class);

    @Override
    public void send(Notification n) {
        log.info("EMAIL to={} subject=\"{}\" idempotencyKey={}", n.recipient(), n.subject(), n.id());
    }
}
