package com.tourledger.supplier.adapter.in.scheduler;

import com.tourledger.supplier.application.port.in.HoldUseCases;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Gives back inventory of holds whose TTL passed. This is the supplier's own safety net: even if the booking
 * saga crashed for good, a forgotten hold cannot block inventory for longer than its TTL.
 * Safe with several instances running: each expiry is an optimistic-locked transaction.
 */
@Component
@ConditionalOnProperty(name = "tourledger.supplier.expiry.enabled", havingValue = "true", matchIfMissing = true)
class HoldExpiryScheduler {

    private static final Logger log = LoggerFactory.getLogger(HoldExpiryScheduler.class);
    private static final int BATCH = 500;

    private final HoldUseCases holds;

    HoldExpiryScheduler(HoldUseCases holds) {
        this.holds = holds;
    }

    @Scheduled(fixedDelayString = "${tourledger.supplier.expiry.interval:PT30S}")
    void expire() {
        int expired = holds.expireDueHolds(BATCH);
        if (expired > 0) {
            log.info("expired {} holds past their TTL", expired);
        }
    }
}
