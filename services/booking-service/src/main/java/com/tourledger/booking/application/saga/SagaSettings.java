package com.tourledger.booking.application.saga;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * @param lease                     how long a runner owns a saga before another instance may resume it
 * @param timeout                   saga deadline. Must be shorter than the supplier hold TTL (15 min), so we
 *                                  confirm or compensate before holds expire under us
 * @param retryBase                 first backoff after a step made no progress; doubles per attempt (with jitter)
 * @param retryMax                  backoff cap
 * @param pollBatch                 sagas claimed per poll by the recovery worker
 * @param compensationMaxAttempts   compensation attempts without progress before the saga is parked in
 *                                  NEEDS_ATTENTION and a human is alerted (compensation itself has no deadline)
 * @param paymentReplyTimeout       how long a saga waits for a payment reply before a poll records that it is late
 *                                  (it keeps waiting: the reply is durable on Kafka, see ADR-0014)
 */
@ConfigurationProperties("tourledger.saga")
public record SagaSettings(Duration lease, Duration timeout, Duration retryBase, Duration retryMax, int pollBatch,
                           int compensationMaxAttempts, Duration paymentReplyTimeout) {

    public SagaSettings {
        lease = lease == null ? Duration.ofSeconds(30) : lease;
        timeout = timeout == null ? Duration.ofMinutes(10) : timeout;
        retryBase = retryBase == null ? Duration.ofMillis(500) : retryBase;
        retryMax = retryMax == null ? Duration.ofSeconds(30) : retryMax;
        pollBatch = pollBatch <= 0 ? 50 : pollBatch;
        compensationMaxAttempts = compensationMaxAttempts <= 0 ? 20 : compensationMaxAttempts;
        paymentReplyTimeout = paymentReplyTimeout == null ? Duration.ofSeconds(30) : paymentReplyTimeout;
    }

    /** Exponential backoff with "equal jitter": half fixed, half random, so retries of many sagas spread out. */
    public Duration backoff(int attempt, double random) {
        long capped = Math.min(retryMax.toMillis(), retryBase.toMillis() * (1L << Math.min(attempt, 20)));
        return Duration.ofMillis(capped / 2 + (long) (random * (capped / 2.0)));
    }
}
