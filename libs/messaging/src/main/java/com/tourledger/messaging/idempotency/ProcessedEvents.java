package com.tourledger.messaging.idempotency;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * Idempotent-consumer guard (ADR-0009). Kafka delivers at least once, so every consumer records the eventId it
 * handled <b>in the same database transaction as its side effect</b>:
 * <pre>
 * &#64;Transactional
 * void handle(Event e) {
 *     if (!processedEvents.markProcessed(e.eventId(), "notification-service")) return;   // duplicate: skip
 *     ... side effect ...
 * }
 * </pre>
 * If the side effect rolls back, so does the marker, and the redelivery is processed again. If the side effect
 * commits, a redelivery hits the primary key and is skipped. Exactly-once EFFECT on top of at-least-once delivery.
 *
 * <p>{@code Propagation.MANDATORY}: marking outside a transaction would break that coupling, so it is refused.
 *
 * <p>Table (each service creates it in its own Flyway migration):
 * <pre>
 * CREATE TABLE processed_event (
 *     event_id     UUID         NOT NULL,
 *     consumer     VARCHAR(100) NOT NULL,
 *     processed_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
 *     PRIMARY KEY (event_id, consumer));
 * </pre>
 */
public class ProcessedEvents {

    private final JdbcClient jdbc;

    public ProcessedEvents(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @return true the first time this consumer sees {@code eventId}; false for a duplicate */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean markProcessed(UUID eventId, String consumer) {
        return jdbc.sql("""
                        INSERT INTO processed_event (event_id, consumer) VALUES (:eventId, :consumer)
                        ON CONFLICT DO NOTHING
                        """)
                .param("eventId", eventId)
                .param("consumer", consumer)
                .update() == 1;
    }

    /**
     * Markers only need to outlive the longest possible redelivery (topic retention + replay window).
     * @return rows deleted
     */
    public int purgeOlderThan(Instant cutoff) {
        return jdbc.sql("DELETE FROM processed_event WHERE processed_at < :cutoff")
                .param("cutoff", Timestamp.from(cutoff))
                .update();
    }
}
