package com.tourledger.messaging.outbox;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.springframework.beans.factory.ObjectProvider;

import java.util.HashMap;
import java.util.Map;

/**
 * Uses the application's configured propagator (W3C trace context by default), the same one that writes
 * {@code traceparent} on outgoing HTTP calls, so a Kafka hop and an HTTP hop look identical to the next service.
 * Beans are looked up per call: tests run with tracing off, and then there is simply nothing to capture.
 */
final class MicrometerTraceContextCapture implements TraceContextCapture {

    private final ObjectProvider<Tracer> tracer;
    private final ObjectProvider<Propagator> propagator;

    MicrometerTraceContextCapture(ObjectProvider<Tracer> tracer, ObjectProvider<Propagator> propagator) {
        this.tracer = tracer;
        this.propagator = propagator;
    }

    @Override
    public Map<String, String> current() {
        Tracer t = tracer.getIfAvailable();
        Propagator p = propagator.getIfAvailable();
        Span span = t == null ? null : t.currentSpan();
        if (span == null || p == null) {
            return Map.of();
        }
        Map<String, String> carrier = new HashMap<>();
        p.inject(span.context(), carrier, Map::put);
        return carrier;
    }
}
