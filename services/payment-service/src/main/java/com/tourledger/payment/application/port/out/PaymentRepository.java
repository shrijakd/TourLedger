package com.tourledger.payment.application.port.out;

import com.tourledger.payment.application.port.in.PaymentQueries.SettlementLine;
import com.tourledger.payment.domain.model.Payment;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentRepository {

    void insert(Payment payment);

    /** Optimistic: fails with OptimisticLockingFailureException if the row changed since it was read. */
    void update(Payment payment);

    Optional<Payment> findById(UUID id);

    Optional<Payment> findByIdempotencyKey(String key);

    List<Payment> findByBooking(UUID bookingId);

    /**
     * Atomically takes a lease on a due PENDING payment (attempts + 1, next attempt pushed by {@code lease}), so the
     * after-commit kick and the recovery poller of every instance never work on it at the same time.
     *
     * <p>Work never attempted ({@code attempts = 0}) can be claimed before it is due: that is the after-commit kick.
     * The recovery poller only sees it once due (the kick grace), and the first claim bumps attempts, so the kick
     * and the poller still cannot both get it.
     *
     * @return the leased payment, or empty if it is not PENDING, not due, or leased by someone else
     */
    Optional<Payment> claim(UUID id, Instant now, Duration lease);

    List<UUID> findDue(Instant now, int limit);

    List<Payment> findPendingCreatedBefore(Instant cutoff);

    /** Charges captured, and refunds completed, in [from, to). */
    List<SettlementLine> settlements(Instant from, Instant to);
}
