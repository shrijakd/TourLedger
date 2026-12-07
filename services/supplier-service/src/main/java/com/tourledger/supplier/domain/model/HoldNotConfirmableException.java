package com.tourledger.supplier.domain.model;

/** Confirming a hold that is no longer HELD (expired, released, rejected). A definitive answer, not a transient error. */
public class HoldNotConfirmableException extends RuntimeException {

    private final HoldStatus status;

    public HoldNotConfirmableException(String holdKey, HoldStatus status) {
        super("hold %s cannot be confirmed, it is %s".formatted(holdKey, status));
        this.status = status;
    }

    public HoldStatus status() {
        return status;
    }
}
