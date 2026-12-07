package com.tourledger.payment.adapter.in.scheduler;

import com.tourledger.payment.application.port.in.ProcessPaymentsUseCase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs on every instance. No leader election needed: each row is leased atomically before the PSP is called.
 */
@Component
@ConditionalOnProperty(name = "tourledger.payment.recovery.enabled", havingValue = "true", matchIfMissing = true)
class RecoveryPoller {

    private static final Logger log = LoggerFactory.getLogger(RecoveryPoller.class);

    private final ProcessPaymentsUseCase processor;

    RecoveryPoller(ProcessPaymentsUseCase processor) {
        this.processor = processor;
    }

    @Scheduled(fixedDelayString = "${tourledger.payment.recovery.interval:PT1S}")
    void poll() {
        try {
            int processed = processor.processDue();
            if (processed > 0) {
                log.debug("recovery poller processed {} item(s)", processed);
            }
        } catch (RuntimeException e) {
            log.warn("recovery poll failed, next tick retries: {}", e.toString());
        }
    }
}
