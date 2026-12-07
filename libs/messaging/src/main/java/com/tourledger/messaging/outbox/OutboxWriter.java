package com.tourledger.messaging.outbox;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

/**
 * Transactional outbox (ADR-0002): INSERTs the serialised message into {@code outbox} within the caller's
 * transaction. Debezium publishes committed rows to Kafka; a rolled-back transaction leaves no message.
 *
 * <p>{@code Propagation.MANDATORY}: calling this outside a transaction is a bug (the message could exist without its
 * state change, or vice versa), so it fails loudly instead of silently opening a transaction of its own.
 *
 * <p>Table (each producing service creates it, plus a publication for Debezium, in its own Flyway migration):
 * <pre>
 * CREATE TABLE outbox (
 *     id UUID PRIMARY KEY, aggregate_type VARCHAR(64) NOT NULL, aggregate_id VARCHAR(64) NOT NULL,
 *     event_type VARCHAR(128) NOT NULL, topic VARCHAR(255) NOT NULL, payload BYTEA NOT NULL,
 *     traceparent VARCHAR(55), tracestate VARCHAR(512), created_at TIMESTAMPTZ NOT NULL DEFAULT now());
 * CREATE PUBLICATION &lt;service&gt;_outbox_pub FOR TABLE outbox;
 * </pre>
 *
 * <p>{@code traceparent}/{@code tracestate}: the trace context of the code that wrote the row (Phase 6, ADR-0019).
 * Debezium turns them into Kafka headers, so the consumer's span is a child of the span that decided to publish,
 * and one trace follows a booking across services even though the outbox breaks the call stack.
 */
public class OutboxWriter {

    static final int TRACEPARENT_MAX = 55;
    static final int TRACESTATE_MAX = 512;

    private final JdbcClient jdbc;
    private final AvroPayloadSerializer serializer;
    private final TraceContextCapture trace;

    public OutboxWriter(JdbcClient jdbc, AvroPayloadSerializer serializer, TraceContextCapture trace) {
        this.jdbc = jdbc;
        this.serializer = serializer;
        this.trace = trace;
    }

    public OutboxWriter(JdbcClient jdbc, AvroPayloadSerializer serializer) {
        this(jdbc, serializer, TraceContextCapture.NONE);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void append(OutboxMessage message) {
        Map<String, String> context = trace.current();
        jdbc.sql("""
                        INSERT INTO outbox (id, aggregate_type, aggregate_id, event_type, topic, payload,
                                            traceparent, tracestate)
                        VALUES (:id, :aggregateType, :aggregateId, :eventType, :topic, :payload,
                                :traceparent, :tracestate)
                        """)
                .param("id", message.eventId())
                .param("aggregateType", message.aggregateType())
                .param("aggregateId", message.aggregateId())
                .param("eventType", message.eventType())
                .param("topic", message.topic())
                .param("payload", serializer.serialize(message.topic(), message.payload()))
                .param("traceparent", fitting(context.get("traceparent"), TRACEPARENT_MAX))
                .param("tracestate", fitting(context.get("tracestate"), TRACESTATE_MAX))
                .update();
    }

    /** Trace context is best effort: a malformed or oversized value is dropped, never allowed to fail the write. */
    private static String fitting(String value, int max) {
        return value == null || value.isBlank() || value.length() > max ? null : value;
    }
}
