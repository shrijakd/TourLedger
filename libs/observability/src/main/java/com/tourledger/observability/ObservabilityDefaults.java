package com.tourledger.observability;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The platform's telemetry conventions as default properties (ADR-0019). The property source is added LAST, so
 * anything in a service's application.yml, an environment variable or a test property wins: these are defaults,
 * not rules.
 *
 * <ul>
 *   <li><b>Traces</b>: every request is sampled locally (sampling is a cost decision made in the collector, which
 *       can tail-sample: keep every error and slow trace, a fraction of the rest). Spans go over OTLP/HTTP to the
 *       collector at {@code OTEL_EXPORTER_OTLP_ENDPOINT}, the standard OpenTelemetry variable.</li>
 *   <li><b>Metrics</b>: every meter is tagged with {@code application} and {@code env}. HTTP, Kafka and all
 *       {@code tourledger.*} timers publish histogram buckets, so Prometheus can compute any percentile across
 *       instances (pre-computed percentiles cannot be aggregated) and attach exemplars (trace ids) to buckets.</li>
 *   <li><b>Kafka</b>: listener and template observations on. The listener continues the trace whose
 *       {@code traceparent} header Debezium copied from the outbox row.</li>
 *   <li><b>Logs</b>: every line carries trace id, span id and correlation id.</li>
 *   <li><b>Pollers</b>: {@code @Scheduled} executions are not observed (a trace per idle poll is noise).</li>
 * </ul>
 */
public class ObservabilityDefaults implements EnvironmentPostProcessor {

    static final String SOURCE_NAME = "tourledgerObservabilityDefaults";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("management.tracing.sampling.probability", "${TRACING_SAMPLING_PROBABILITY:1.0}");
        defaults.put("management.otlp.tracing.endpoint", "${OTEL_EXPORTER_OTLP_ENDPOINT:http://localhost:4318}/v1/traces");
        defaults.put("management.otlp.tracing.export.enabled", "${OTEL_TRACES_EXPORT_ENABLED:true}");

        defaults.put("management.metrics.tags.application", "${spring.application.name:unknown}");
        defaults.put("management.metrics.tags.env", "${TOURLEDGER_ENV:local}");
        defaults.put("management.metrics.distribution.percentiles-histogram.http.server.requests", "true");
        defaults.put("management.metrics.distribution.percentiles-histogram.http.client.requests", "true");
        defaults.put("management.metrics.distribution.percentiles-histogram.spring.kafka.listener", "true");
        defaults.put("management.metrics.distribution.percentiles-histogram.tourledger", "true");

        // Pollers run every second whether or not there is work: one trace per poll would bury the real ones. Work a
        // poller picks up is observed by the service itself (e.g. tourledger.saga.run).
        defaults.put("management.observations.enable.tasks.scheduled.execution", "false");

        defaults.put("spring.kafka.listener.observation-enabled", "true");
        defaults.put("spring.kafka.template.observation-enabled", "true");

        defaults.put("logging.pattern.correlation", "[%X{traceId:-},%X{spanId:-},%X{correlationId:-}] ");

        environment.getPropertySources().addLast(new MapPropertySource(SOURCE_NAME, defaults));
    }
}
