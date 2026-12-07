package com.tourledger.messaging.deadletter;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

public class DeadLetterNotFoundException extends ResponseStatusException {

    public DeadLetterNotFoundException(UUID id) {
        super(HttpStatus.NOT_FOUND, "dead letter " + id + " not found");
    }
}
