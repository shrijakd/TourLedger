package com.tourledger.booking.application.service;

import com.tourledger.booking.application.port.in.SagaAdminUseCases;
import com.tourledger.booking.application.port.out.SagaRepository;
import com.tourledger.booking.application.saga.SagaInstance;
import com.tourledger.booking.application.saga.SagaSettings;
import com.tourledger.booking.application.saga.SagaStartRequested;
import com.tourledger.booking.application.saga.SagaStatus;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

@Service
public class SagaAdminService implements SagaAdminUseCases {

    private final SagaRepository sagas;
    private final TransactionTemplate tx;
    private final ApplicationEventPublisher events;
    private final SagaSettings settings;
    private final Clock clock;

    public SagaAdminService(SagaRepository sagas, TransactionTemplate tx, ApplicationEventPublisher events,
                            SagaSettings settings, Clock clock) {
        this.sagas = sagas;
        this.tx = tx;
        this.events = events;
        this.settings = settings;
        this.clock = clock;
    }

    @Override
    public List<SagaInstance> needingAttention(int limit) {
        return sagas.findByStatus(SagaStatus.NEEDS_ATTENTION, Math.clamp(limit, 1, 500));
    }

    @Override
    public SagaInstance retryCompensation(UUID sagaId) {
        return tx.execute(status -> {
            SagaInstance saga = sagas.find(sagaId).orElseThrow(() -> new NotFoundException("saga " + sagaId));
            if (saga.status() != SagaStatus.NEEDS_ATTENTION) {
                throw new ConflictException("saga " + sagaId + " is " + saga.status() + "; only NEEDS_ATTENTION can be retried");
            }
            saga.resumeCompensation(clock.instant(), settings.lease());
            sagas.update(saga);
            events.publishEvent(new SagaStartRequested(saga.sagaId())); // run right after commit
            return sagas.find(sagaId).orElseThrow();
        });
    }
}
