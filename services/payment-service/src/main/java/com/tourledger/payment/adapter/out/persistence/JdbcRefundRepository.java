package com.tourledger.payment.adapter.out.persistence;

import com.tourledger.kernel.money.Money;
import com.tourledger.payment.application.port.out.RefundRepository;
import com.tourledger.payment.domain.model.Refund;
import com.tourledger.payment.domain.model.RefundStatus;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
class JdbcRefundRepository implements RefundRepository {

    private static final RowMapper<Refund> MAPPER = (rs, i) -> Refund.rehydrate(
            rs.getObject("id", UUID.class),
            rs.getString("idempotency_key"),
            rs.getString("request_fingerprint"),
            rs.getObject("payment_id", UUID.class),
            rs.getObject("booking_id", UUID.class),
            Money.ofMinor(rs.getLong("amount_minor"), rs.getString("currency")),
            rs.getString("reason"),
            rs.getString("correlation_id"),
            rs.getString("causation_id"),
            RefundStatus.valueOf(rs.getString("status")),
            rs.getString("psp_reference"),
            rs.getInt("attempts"),
            rs.getTimestamp("next_attempt_at").toInstant(),
            rs.getString("last_error"),
            JdbcPaymentRepository.instant(rs.getTimestamp("completed_at")),
            rs.getLong("version"));

    private final JdbcClient jdbc;

    JdbcRefundRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(Refund r) {
        jdbc.sql("""
                        INSERT INTO refund (id, idempotency_key, request_fingerprint, payment_id, booking_id,
                                            amount_minor, currency, reason, status, attempts, next_attempt_at,
                                            correlation_id, causation_id, version)
                        VALUES (:id, :key, :fingerprint, :paymentId, :bookingId, :amount, :currency, :reason, :status,
                                :attempts, :next, :correlationId, :causationId, :version)
                        """)
                .param("id", r.id())
                .param("key", r.idempotencyKey())
                .param("fingerprint", r.fingerprint())
                .param("paymentId", r.paymentId())
                .param("bookingId", r.bookingId())
                .param("amount", r.amount().amountMinor())
                .param("currency", r.amount().currencyCode())
                .param("reason", r.reason())
                .param("status", r.status().name())
                .param("attempts", r.attempts())
                .param("next", Timestamp.from(r.nextAttemptAt()))
                .param("correlationId", r.correlationId())
                .param("causationId", r.causationId())
                .param("version", r.version())
                .update();
    }

    @Override
    public void update(Refund r) {
        int rows = jdbc.sql("""
                        UPDATE refund
                           SET status = :status, psp_reference = :pspReference, next_attempt_at = :next,
                               last_error = :lastError, completed_at = :completedAt, version = version + 1,
                               updated_at = now()
                         WHERE id = :id AND version = :version
                        """)
                .param("status", r.status().name())
                .param("pspReference", r.pspReference().orElse(null))
                .param("next", Timestamp.from(r.nextAttemptAt()))
                .param("lastError", r.lastError().orElse(null))
                .param("completedAt", r.completedAt().map(Timestamp::from).orElse(null))
                .param("id", r.id())
                .param("version", r.version())
                .update();
        if (rows != 1) {
            throw new OptimisticLockingFailureException("refund " + r.id() + " was modified concurrently");
        }
    }

    @Override
    public Optional<Refund> findById(UUID id) {
        return jdbc.sql("SELECT * FROM refund WHERE id = :id").param("id", id).query(MAPPER).optional();
    }

    @Override
    public Optional<Refund> findByIdempotencyKey(String key) {
        return jdbc.sql("SELECT * FROM refund WHERE idempotency_key = :key").param("key", key).query(MAPPER).optional();
    }

    @Override
    public List<Refund> findByPayment(UUID paymentId) {
        return jdbc.sql("SELECT * FROM refund WHERE payment_id = :paymentId ORDER BY created_at")
                .param("paymentId", paymentId).query(MAPPER).list();
    }

    @Override
    public Optional<Refund> claim(UUID id, Instant now, Duration lease) {
        return jdbc.sql("""
                        UPDATE refund
                           SET attempts = attempts + 1, next_attempt_at = :leaseUntil, version = version + 1,
                               updated_at = now()
                         WHERE id = :id AND status = 'PENDING' AND (next_attempt_at <= :now OR attempts = 0)
                        RETURNING *
                        """)
                .param("id", id)
                .param("leaseUntil", Timestamp.from(now.plus(lease)))
                .param("now", Timestamp.from(now))
                .query(MAPPER)
                .optional();
    }

    @Override
    public List<UUID> findDue(Instant now, int limit) {
        return jdbc.sql("""
                        SELECT id FROM refund WHERE status = 'PENDING' AND next_attempt_at <= :now
                        ORDER BY next_attempt_at LIMIT :limit
                        """)
                .param("now", Timestamp.from(now))
                .param("limit", limit)
                .query(UUID.class)
                .list();
    }

    @Override
    public List<Refund> findPendingCreatedBefore(Instant cutoff) {
        return jdbc.sql("SELECT * FROM refund WHERE status = 'PENDING' AND created_at < :cutoff ORDER BY created_at")
                .param("cutoff", Timestamp.from(cutoff))
                .query(MAPPER)
                .list();
    }
}
