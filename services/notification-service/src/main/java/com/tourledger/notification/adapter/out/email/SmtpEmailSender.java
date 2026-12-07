package com.tourledger.notification.adapter.out.email;

import com.tourledger.notification.application.port.out.NotificationSender;
import com.tourledger.notification.domain.model.Notification;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * Sends notifications as e-mail over SMTP (Mailpit locally, any relay in production).
 *
 * <p><b>At-least-once, deduplicated downstream.</b> The dispatcher may send a notification twice (crash after the
 * SMTP server accepted it, before SENT was stored). SMTP has no idempotency key, so the notification id becomes the
 * {@code Message-ID} ({@code <id@tourledger>}): mail systems and clients treat two messages with the same Message-ID
 * as one, and support can find the exact mail by id. Spring's sender keeps an explicitly set Message-ID.
 *
 * <p>Any failure (server down, timeout, rejected recipient) is a {@link MailException}: the dispatcher retries with
 * backoff and marks the notification FAILED after {@code max-send-attempts}.
 */
@Component
@ConditionalOnProperty(name = "tourledger.notification.email.transport", havingValue = "smtp")
class SmtpEmailSender implements NotificationSender {

    private static final Logger log = LoggerFactory.getLogger(SmtpEmailSender.class);

    private final JavaMailSender mail;
    private final InternetAddress from;

    SmtpEmailSender(JavaMailSender mail, @Value("${tourledger.notification.email.from}") String from)
            throws jakarta.mail.internet.AddressException {
        this.mail = mail;
        this.from = new InternetAddress(from, true);
    }

    @Override
    public void send(Notification n) {
        MimeMessage message = mail.createMimeMessage();
        try {
            MimeMessageHelper helper = new MimeMessageHelper(message, false, StandardCharsets.UTF_8.name());
            helper.setFrom(from);
            helper.setTo(n.recipient());
            helper.setSubject(n.subject());
            helper.setText(EmailTemplate.plainText(n));
            message.setHeader("Message-ID", messageId(n));
            message.setHeader("X-TourLedger-Booking", n.bookingId().toString());
            message.setHeader("X-TourLedger-Notification", n.id().toString());
        } catch (MessagingException e) {
            throw new IllegalArgumentException("cannot build e-mail for notification " + n.id() + ": " + e.getMessage(), e);
        }
        mail.send(message);
        log.info("e-mail sent: notification={} type={} to={}", n.id(), n.type(), n.recipient());
    }

    static String messageId(Notification n) {
        return "<" + n.id() + "@tourledger>";
    }
}
