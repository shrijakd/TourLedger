package com.tourledger.notification.application.port.out;

import java.util.Optional;

/** Where customer contact details come from (a CRM in real life; a table here). */
public interface ContactDirectory {

    Optional<String> emailOf(String customerId);

    void upsert(String customerId, String email);
}
