package com.tourledger.observability;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ObservabilityDefaultsTest {

    @Test
    void providesDefaultsThatServicesCanOverride() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("application", Map.of(
                "spring.application.name", "booking-service",
                "management.tracing.sampling.probability", "0.1")));

        new ObservabilityDefaults().postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("management.tracing.sampling.probability")).isEqualTo("0.1");
        assertThat(env.getProperty("management.metrics.tags.application")).isEqualTo("booking-service");
        assertThat(env.getProperty("spring.kafka.listener.observation-enabled")).isEqualTo("true");
        assertThat(env.getProperty("management.otlp.tracing.endpoint")).endsWith("/v1/traces");
    }

    @Test
    void theCollectorEndpointComesFromTheStandardOtelVariable() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("os", Map.of(
                "OTEL_EXPORTER_OTLP_ENDPOINT", "http://otel-collector:4318")));

        new ObservabilityDefaults().postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("management.otlp.tracing.endpoint")).isEqualTo("http://otel-collector:4318/v1/traces");
    }
}
