package com.tourledger.payment.application.service;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * @param lease          how long one processor owns a payment; longer than the PSP timeout, so a slow call is
 *                       not repeated by another instance while it is still running
 * @param initialBackoff first wait after an unknown outcome; doubles per attempt up to {@code maxBackoff}
 * @param pollBatch      due items per recovery tick
 * @param kickGrace      a new charge or refund is due for the recovery poller only this long after it was accepted:
 *                       the after-commit kick handles it first (in the trace of the command), the poller is the
 *                       safety net for a lost kick, not a competitor for every new payment
 */
@ConfigurationProperties("tourledger.payment.processing")
public record ProcessingSettings(
        @DefaultValue("30s") Duration lease,
        @DefaultValue("1s") Duration initialBackoff,
        @DefaultValue("1m") Duration maxBackoff,
        @DefaultValue("50") int pollBatch,
        @DefaultValue("5s") Duration kickGrace) {

    Duration backoff(int attempts) {
        long factor = 1L << Math.min(Math.max(attempts - 1, 0), 20);
        Duration next = initialBackoff.multipliedBy(factor);
        return next.compareTo(maxBackoff) > 0 ? maxBackoff : next;
    }
}
