package com.tourledger.notification.application.service;

/**
 * No contact details for the customer (yet). RETRYABLE on purpose: customer data is often synced from a CRM a few
 * seconds or minutes after the booking. If retries run out, the event is dead-lettered; after the data is fixed,
 * an operator replays it.
 */
public class UnknownRecipientException extends RuntimeException {

    public UnknownRecipientException(String customerId) {
        super("no contact details for customer " + customerId);
    }
}
