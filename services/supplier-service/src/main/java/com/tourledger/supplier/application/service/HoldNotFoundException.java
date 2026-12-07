package com.tourledger.supplier.application.service;

public class HoldNotFoundException extends RuntimeException {

    public HoldNotFoundException(String holdKey) {
        super("hold " + holdKey + " does not exist");
    }
}
