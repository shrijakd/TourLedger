package com.tourledger.payment.application.service;

import com.tourledger.payment.application.port.in.ProcessPaymentsUseCase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Starts the PSP call right after the command transaction commits, on a virtual thread, so the Kafka listener is
 * not blocked by PSP latency. It is only an optimisation: if this never runs (crash between commit and kick, full
 * executor), the recovery poller finds the PENDING row a moment later. Correctness never depends on the kick.
 */
@Component
class PspWorkKicker {

    private static final Logger log = LoggerFactory.getLogger(PspWorkKicker.class);

    private final ProcessPaymentsUseCase processor;

    PspWorkKicker(ProcessPaymentsUseCase processor) {
        this.processor = processor;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void onAccepted(PspWorkAccepted work) {
        try {
            switch (work.kind()) {
                case PAYMENT -> processor.processPayment(work.id());
                case REFUND -> processor.processRefund(work.id());
            }
        } catch (RuntimeException e) {
            log.warn("kick for {} {} failed, the recovery poller will retry: {}", work.kind(), work.id(), e.toString());
        }
    }
}
