package com.tourledger.payment.application.port.out;

/** The PSP call failed; whether money moved is UNKNOWN. Retryable, but only after asking the PSP for the status. */
public class PaymentProviderException extends RuntimeException {

    public PaymentProviderException(String message) {
        super(message);
    }

    public PaymentProviderException(String message, Throwable cause) {
        super(message, cause);
    }
}
