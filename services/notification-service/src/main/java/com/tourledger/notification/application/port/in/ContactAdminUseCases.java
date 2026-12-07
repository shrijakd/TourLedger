package com.tourledger.notification.application.port.in;

/** Fixing data is the usual "fix" before replaying a dead letter (e.g. a missing customer contact). */
public interface ContactAdminUseCases {

    void upsertContact(String customerId, String email);
}
