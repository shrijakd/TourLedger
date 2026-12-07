package com.tourledger.booking.application.port.out;

import com.tourledger.booking.application.saga.SagaInstance;
import com.tourledger.booking.application.saga.SagaStatus;
import com.tourledger.booking.domain.model.Ids.BookingId;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SagaRepository {

    void insert(SagaInstance saga);

    Optional<SagaInstance> find(UUID sagaId);

    Optional<SagaInstance> findByBooking(BookingId bookingId);

    /** @throws org.springframework.dao.OptimisticLockingFailureException on a concurrent update */
    void update(SagaInstance saga);

    /**
     * Atomically claims up to {@code limit} active sagas that are due, by pushing their {@code next_attempt_at}
     * to {@code leaseUntil} (a lease) and bumping their version (a fencing token: a stale runner whose lease
     * expired can no longer write). Uses {@code FOR UPDATE SKIP LOCKED}, so concurrent pollers on several
     * instances never claim the same saga.
     */
    List<UUID> claimDue(Instant now, Instant leaseUntil, int limit);

    /** Oldest first; used by operators to list sagas in NEEDS_ATTENTION. */
    List<SagaInstance> findByStatus(SagaStatus status, int limit);
}
