package com.tourledger.notification.application.service;

import com.tourledger.notification.application.port.in.DispatchNotificationsUseCase;
import com.tourledger.notification.application.port.out.NotificationRepository;
import com.tourledger.notification.application.port.out.NotificationSender;
import com.tourledger.notification.domain.model.Notification;
import com.tourledger.notification.domain.model.NotificationStatus;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * Sends PENDING notifications outside any transaction: claim (lease) → send → record the result. The same
 * "lease, call, record" shape as the booking saga, for the same reason: never hold a DB transaction open across a
 * remote call.
 */
@Service
public class NotificationDispatcher implements DispatchNotificationsUseCase {

    private static final Logger log = LoggerFactory.getLogger(NotificationDispatcher.class);
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final int BATCH = 50;

    private final NotificationRepository notifications;
    private final NotificationSender sender;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final int maxAttempts;
    private final ObservationRegistry observations;

    public NotificationDispatcher(NotificationRepository notifications, NotificationSender sender,
                                  TransactionTemplate tx, Clock clock,
                                  @Value("${tourledger.notification.max-send-attempts:5}") int maxAttempts,
                                  ObservationRegistry observations) {
        this.observations = observations;
        this.notifications = notifications;
        this.sender = sender;
        this.tx = tx;
        this.clock = clock;
        this.maxAttempts = maxAttempts;
    }

    @Override
    public int dispatchDue() {
        Instant now = clock.instant();
        List<Notification> due = tx.execute(s -> notifications.claimDue(now, now.plus(LEASE), BATCH));
        for (Notification n : due) {
            Observation observation = Observation.createNotStarted("tourledger.notifications.send", observations)
                    .contextualName("send " + n.type().name().toLowerCase(Locale.ROOT))
                    .lowCardinalityKeyValue("type", n.type().name())
                    .highCardinalityKeyValue("notification.id", n.id().toString())
                    .start();
            try (Observation.Scope ignored = observation.openScope()) {
                send(n, observation);
                tx.executeWithoutResult(s -> notifications.update(n));
            } finally {
                observation.stop();
            }
        }
        return due.size();
    }

    /**
     * {@code tourledger.notifications.send{type, outcome}}: sent, retry (will be tried again) or failed (gave up after
     * max attempts: the customer was not told, an operator must act). ADR-0019.
     */
    private void send(Notification n, Observation observation) {
        try {
            sender.send(n);
            n.markSent(clock.instant());
            observation.lowCardinalityKeyValue("outcome", "sent");
        } catch (RuntimeException e) {
            Duration backoff = Duration.ofSeconds(Math.min(300, 1L << Math.min(n.attempts() + 1, 8)));
            n.recordSendFailure(e.toString(), clock.instant(), backoff, maxAttempts);
            observation.lowCardinalityKeyValue("outcome", n.status() == NotificationStatus.FAILED ? "failed" : "retry");
            observation.error(e);
            log.warn("notification {} send failed (attempt {}): {}", n.id(), n.attempts(), e.toString());
        }
    }
}
