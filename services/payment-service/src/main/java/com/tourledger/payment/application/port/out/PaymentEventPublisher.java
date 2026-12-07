package com.tourledger.payment.application.port.out;

import com.tourledger.payment.domain.model.Payment;
import com.tourledger.payment.domain.model.Refund;

/** Saga replies, written to the outbox in the same transaction as the state change (MANDATORY). */
public interface PaymentEventPublisher {

    void captured(Payment payment);

    void declined(Payment payment);

    void refunded(Refund refund, Payment payment);
}
