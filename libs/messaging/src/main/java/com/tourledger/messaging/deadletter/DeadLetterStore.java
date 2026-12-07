package com.tourledger.messaging.deadletter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistent view of each consumer's dead-letter topic: searchable, with a status, replayable by id.
 * The DLT topic itself still holds the messages (retention 7 d); this table is what operators work with.
 *
 * <p>Table (each consuming service creates it in its own Flyway migration):
 * <pre>
 * CREATE TABLE dead_letter (
 *     id            UUID PRIMARY KEY,
 *     consumer      VARCHAR(100) NOT NULL,
 *     source_topic  VARCHAR(255) NOT NULL,
 *     dlt_topic     VARCHAR(255) NOT NULL,
 *     dlt_partition INT          NOT NULL,
 *     dlt_offset    BIGINT       NOT NULL,
 *     message_key   VARCHAR(255),
 *     payload       BYTEA,
 *     headers       JSONB        NOT NULL DEFAULT '{}',
 *     event_id      VARCHAR(64),
 *     event_type    VARCHAR(128),
 *     error_class   VARCHAR(255),
 *     error_message TEXT,
 *     status        VARCHAR(16)  NOT NULL,
 *     failed_at     TIMESTAMPTZ  NOT NULL,
 *     replayed_at   TIMESTAMPTZ,
 *     replay_count  INT          NOT NULL DEFAULT 0,
 *     replay_of     UUID,
 *     note          TEXT,
 *     UNIQUE (dlt_topic, dlt_partition, dlt_offset));   -- re-consuming the DLT never duplicates a row
 * </pre>
 */
public class DeadLetterStore {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, String>> HEADER_MAP = new TypeReference<>() {
    };

    private final JdbcClient jdbc;

    public DeadLetterStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @return true if stored, false if this DLT record (topic, partition, offset) was stored before */
    public boolean save(DeadLetter d) {
        return jdbc.sql("""
                        INSERT INTO dead_letter (id, consumer, source_topic, dlt_topic, dlt_partition, dlt_offset,
                            message_key, payload, headers, event_id, event_type, error_class, error_message, status,
                            failed_at, replay_count, replay_of)
                        VALUES (:id, :consumer, :sourceTopic, :dltTopic, :partition, :offset, :key, :payload,
                            CAST(:headers AS jsonb), :eventId, :eventType, :errorClass, :errorMessage, :status,
                            :failedAt, 0, :replayOf)
                        ON CONFLICT (dlt_topic, dlt_partition, dlt_offset) DO NOTHING
                        """)
                .param("id", d.id())
                .param("consumer", d.consumer())
                .param("sourceTopic", d.sourceTopic())
                .param("dltTopic", d.dltTopic())
                .param("partition", d.dltPartition())
                .param("offset", d.dltOffset())
                .param("key", d.messageKey())
                .param("payload", d.payload())
                .param("headers", encode(d.headers()))
                .param("eventId", d.eventId())
                .param("eventType", d.eventType())
                .param("errorClass", d.errorClass())
                .param("errorMessage", d.errorMessage())
                .param("status", d.status().name())
                .param("failedAt", Timestamp.from(d.failedAt()))
                .param("replayOf", d.replayOf())
                .update() == 1;
    }

    /** Messages waiting for an operator: the number behind the "parked dead letters" alert. */
    public long countParked() {
        return jdbc.sql("SELECT count(*) FROM dead_letter WHERE status = 'PARKED'").query(Long.class).single();
    }

    public Optional<DeadLetter> find(UUID id) {
        return jdbc.sql("SELECT * FROM dead_letter WHERE id = :id").param("id", id).query(MAPPER).optional();
    }

    public List<DeadLetter> list(DeadLetterStatus status, int limit) {
        return jdbc.sql("SELECT * FROM dead_letter WHERE status = :status ORDER BY failed_at LIMIT :limit")
                .param("status", status.name())
                .param("limit", limit)
                .query(MAPPER)
                .list();
    }

    /** Conditional on the status, so two operators replaying at once cannot both win. */
    public boolean markReplayed(UUID id, Instant at) {
        return jdbc.sql("""
                        UPDATE dead_letter SET status = 'REPLAYED', replayed_at = :at, replay_count = replay_count + 1
                         WHERE id = :id AND status = 'PARKED'
                        """)
                .param("id", id)
                .param("at", Timestamp.from(at))
                .update() == 1;
    }

    public boolean markDiscarded(UUID id, String note) {
        return jdbc.sql("UPDATE dead_letter SET status = 'DISCARDED', note = :note WHERE id = :id AND status = 'PARKED'")
                .param("id", id)
                .param("note", note)
                .update() == 1;
    }

    private static final RowMapper<DeadLetter> MAPPER = (rs, i) -> new DeadLetter(
            rs.getObject("id", UUID.class),
            rs.getString("consumer"),
            rs.getString("source_topic"),
            rs.getString("dlt_topic"),
            rs.getInt("dlt_partition"),
            rs.getLong("dlt_offset"),
            rs.getString("message_key"),
            rs.getBytes("payload"),
            decode(rs.getString("headers")),
            rs.getString("event_id"),
            rs.getString("event_type"),
            rs.getString("error_class"),
            rs.getString("error_message"),
            DeadLetterStatus.valueOf(rs.getString("status")),
            rs.getTimestamp("failed_at").toInstant(),
            rs.getTimestamp("replayed_at") == null ? null : rs.getTimestamp("replayed_at").toInstant(),
            rs.getInt("replay_count"),
            rs.getObject("replay_of", UUID.class),
            rs.getString("note"));

    /** Header values are arbitrary bytes: stored base64 in JSON, so the table stays queryable by header name. */
    static String encode(Map<String, byte[]> headers) {
        Map<String, String> encoded = new LinkedHashMap<>();
        headers.forEach((k, v) -> encoded.put(k, v == null ? null : Base64.getEncoder().encodeToString(v)));
        try {
            return JSON.writeValueAsString(encoded);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static Map<String, byte[]> decode(String json) {
        try {
            Map<String, byte[]> headers = new LinkedHashMap<>();
            JSON.readValue(json == null ? "{}" : json, HEADER_MAP)
                    .forEach((k, v) -> headers.put(k, v == null ? null : Base64.getDecoder().decode(v)));
            return headers;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
