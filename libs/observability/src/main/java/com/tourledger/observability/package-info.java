/**
 * Telemetry conventions shared by every TourLedger service (ADR-0019).
 * <ul>
 *   <li>{@link com.tourledger.observability.ObservabilityDefaults}: defaults for tracing, metrics and Kafka
 *       observation, applied with the lowest precedence so a service or environment can override any of them.</li>
 *   <li>{@link com.tourledger.observability.ObservabilityAutoConfiguration}: the correlation id in logs and spans,
 *       trace context carried into Spring's executors.</li>
 *   <li>{@link com.tourledger.observability.TracingExecutors}: the same for executors a service creates itself.</li>
 *   <li>{@link com.tourledger.observability.CachedSnapshot}: gauges backed by a database query, refreshed at most
 *       once per interval whatever the scrape rate.</li>
 * </ul>
 */
package com.tourledger.observability;
