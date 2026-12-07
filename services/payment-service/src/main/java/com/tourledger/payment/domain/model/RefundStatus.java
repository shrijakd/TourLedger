package com.tourledger.payment.domain.model;

/** PENDING (not sent, or outcome unknown) → SUCCEEDED. A refund of a captured payment is retried until it succeeds. */
public enum RefundStatus {
    PENDING, SUCCEEDED
}
