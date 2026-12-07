package com.tourledger.booking.application.port.in;

import com.tourledger.booking.application.saga.SagaInstance;

import java.util.List;
import java.util.UUID;

/** Operator actions for sagas that automation could not finish. */
public interface SagaAdminUseCases {

    /** Sagas parked in NEEDS_ATTENTION, oldest first. */
    List<SagaInstance> needingAttention(int limit);

    /** After fixing the cause (supplier back, data corrected): resume compensation now. */
    SagaInstance retryCompensation(UUID sagaId);
}
