package com.tourledger.messaging.deadletter;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

public class DeadLetterStateException extends ResponseStatusException {

    public DeadLetterStateException(UUID id, DeadLetterStatus status) {
        super(HttpStatus.CONFLICT, "dead letter " + id + " is " + status + "; only PARKED letters can be replayed or discarded");
    }
}
