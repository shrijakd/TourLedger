package com.tourledger.payment.application.port.out;

import com.tourledger.payment.domain.model.Refund;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RefundRepository {

    void insert(Refund refund);

    void update(Refund refund);

    Optional<Refund> findById(UUID id);

    Optional<Refund> findByIdempotencyKey(String key);

    List<Refund> findByPayment(UUID paymentId);

    /** Same lease semantics as {@link PaymentRepository#claim}. */
    Optional<Refund> claim(UUID id, Instant now, Duration lease);

    List<UUID> findDue(Instant now, int limit);

    List<Refund> findPendingCreatedBefore(Instant cutoff);
}
