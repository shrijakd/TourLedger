package com.tourledger.messaging.outbox;

import java.util.Map;

/**
 * Captures the W3C trace context of the current span ({@code traceparent}, optionally {@code tracestate}) so the
 * outbox row can carry it. Debezium copies both columns into Kafka headers (connector config
 * {@code table.fields.additional.placement}); the consumer's listener observation continues the trace from them.
 * Without this, every Kafka hop would start a new trace: the outbox breaks the call stack, so it must carry the
 * context explicitly (ADR-0019).
 */
@FunctionalInterface
public interface TraceContextCapture {

    TraceContextCapture NONE = Map::of;

    /** @return header name to value; empty when there is no current span */
    Map<String, String> current();
}
