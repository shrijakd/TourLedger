package com.tourledger.payment.application.port.in;

import java.util.UUID;

/** Talks to the payment provider for recorded work. Safe to call any number of times, from any instance. */
public interface ProcessPaymentsUseCase {

    void processPayment(UUID paymentId);

    void processRefund(UUID refundId);

    /** Processes work that is due: new work whose kick was lost, and unknown outcomes waiting for a status lookup. */
    int processDue();
}
