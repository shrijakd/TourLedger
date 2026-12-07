package com.tourledger.supplier.adapter.in.web.simulation;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Map;

/**
 * Fault-injection configuration. Initial values come from {@code tourledger.simulation.*}; can be replaced at
 * runtime through {@code PUT /api/v1/admin/simulation}.
 *
 * @param defaults     profile for supplier types without their own entry
 * @param types        per supplier type overrides, e.g. {@code COACH -> 30% errors}
 * @param slowResponse how long a "timeout" response takes (should exceed the booking-service read timeout)
 */
@ConfigurationProperties("tourledger.simulation")
public record SimulationSettings(FaultProfile defaults, Map<String, FaultProfile> types, Duration slowResponse) {

    public SimulationSettings {
        defaults = defaults == null ? FaultProfile.healthy() : defaults;
        types = types == null ? Map.of() : Map.copyOf(types);
        slowResponse = slowResponse == null ? Duration.ofSeconds(10) : slowResponse;
    }

    public FaultProfile profileFor(String supplierType) {
        return supplierType == null ? defaults : types.getOrDefault(supplierType, defaults);
    }
}
