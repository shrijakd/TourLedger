/**
 * Driven adapter to supplier-service over HTTP (RestClient on the JDK HttpClient), wrapped in Resilience4j
 * retry + circuit breaker + bulkhead per supplier type. Maps HTTP answers to definitive or UNKNOWN outcomes.
 */
package com.tourledger.booking.adapter.out.supplier;
