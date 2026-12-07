package com.tourledger.notification.adapter.out.persistence;

import com.tourledger.notification.application.port.out.NotificationRepository;
import com.tourledger.notification.domain.model.Notification;
import com.tourledger.notification.domain.model.NotificationStatus;
import com.tourledger.notification.domain.model.NotificationType;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
class JdbcNotificationRepository implements NotificationRepository {

    private static final RowMapper<Notification> MAPPER = (rs, i) -> new Notification(
            rs.getObject("id", UUID.class),
            rs.getObject("source_event_id", UUID.class),
            rs.getObject("booking_id", UUID.class),
            rs.getString("customer_id"),
            rs.getString("recipient"),
            NotificationType.valueOf(rs.getString("type")),
            rs.getString("subject"),
            rs.getString("body"),
            NotificationStatus.valueOf(rs.getString("status")),
            rs.getInt("attempts"),
            rs.getTimestamp("next_attempt_at").toInstant(),
            rs.getString("last_error"),
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("sent_at") == null ? null : rs.getTimestamp("sent_at").toInstant());

    private final JdbcClient jdbc;

    JdbcNotificationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(Notification n) {
        jdbc.sql("""
                        INSERT INTO notification (id, source_event_id, booking_id, customer_id, recipient, type, subject,
                                                  body, status, attempts, next_attempt_at, created_at)
                        VALUES (:id, :eventId, :bookingId, :customerId, :recipient, :type, :subject, :body, :status,
                                :attempts, :next, :createdAt)
                        """)
                .param("id", n.id())
                .param("eventId", n.sourceEventId())
                .param("bookingId", n.bookingId())
                .param("customerId", n.customerId())
                .param("recipient", n.recipient())
                .param("type", n.type().name())
                .param("subject", n.subject())
                .param("body", n.body())
                .param("status", n.status().name())
                .param("attempts", n.attempts())
                .param("next", Timestamp.from(n.nextAttemptAt()))
                .param("createdAt", Timestamp.from(n.createdAt()))
                .update();
    }

    @Override
    public void update(Notification n) {
        jdbc.sql("""
                        UPDATE notification SET status = :status, attempts = :attempts, next_attempt_at = :next,
                                                last_error = :lastError, sent_at = :sentAt
                         WHERE id = :id
                        """)
                .param("status", n.status().name())
                .param("attempts", n.attempts())
                .param("next", Timestamp.from(n.nextAttemptAt()))
                .param("lastError", n.lastError())
                .param("sentAt", n.sentAt() == null ? null : Timestamp.from(n.sentAt()))
                .param("id", n.id())
                .update();
    }

    @Override
    public List<Notification> findByBooking(UUID bookingId) {
        return jdbc.sql("SELECT * FROM notification WHERE booking_id = :id ORDER BY created_at")
                .param("id", bookingId).query(MAPPER).list();
    }

    @Override
    public List<Notification> claimDue(Instant now, Instant leaseUntil, int limit) {
        return jdbc.sql("""
                        UPDATE notification SET next_attempt_at = :leaseUntil
                         WHERE id IN (SELECT id FROM notification
                                       WHERE status = 'PENDING' AND next_attempt_at <= :now
                                       ORDER BY next_attempt_at LIMIT :limit
                                       FOR UPDATE SKIP LOCKED)
                        RETURNING *
                        """)
                .param("leaseUntil", Timestamp.from(leaseUntil))
                .param("now", Timestamp.from(now))
                .param("limit", limit)
                .query(MAPPER)
                .list();
    }
}
