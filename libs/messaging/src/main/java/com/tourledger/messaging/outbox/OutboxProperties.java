package com.tourledger.messaging.outbox;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * @param enabled             the service owns an {@code outbox} table (producers only; consumers leave it off)
 * @param schemaRegistryUrl   Schema Registry used by the serializer; {@code mock://<scope>} in tests
 * @param autoRegisterSchemas true for local development. In production schemas are registered by CI and the
 *                            service only VALIDATES against them (a service must not be able to change a contract)
 * @param retention           how long published rows are kept for audit and manual re-publish
 */
@ConfigurationProperties("tourledger.outbox")
public record OutboxProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("http://localhost:8081") String schemaRegistryUrl,
        @DefaultValue("true") boolean autoRegisterSchemas,
        @DefaultValue("7d") Duration retention) {
}
