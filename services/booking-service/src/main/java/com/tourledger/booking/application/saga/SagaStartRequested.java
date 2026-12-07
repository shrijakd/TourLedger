package com.tourledger.booking.application.saga;

import java.util.UUID;

/** In-process signal "a saga was committed, start it now" (handled after commit by {@link SagaRunner}). */
public record SagaStartRequested(UUID sagaId) {
}
