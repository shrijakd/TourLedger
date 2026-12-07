package com.tourledger.booking.adapter.out.supplier;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * HTTP settings for the supplier-service client. The read timeout must stay well below the saga lease, otherwise a
 * slow call could outlive the lease and two runners would talk to the supplier at the same time (harmless thanks to
 * idempotent keys, but wasteful).
 */
@ConfigurationProperties("tourledger.supplier-client")
public record SupplierClientProperties(
        @DefaultValue("http://localhost:8102") String baseUrl,
        @DefaultValue("1s") Duration connectTimeout,
        @DefaultValue("2s") Duration readTimeout) {
}
