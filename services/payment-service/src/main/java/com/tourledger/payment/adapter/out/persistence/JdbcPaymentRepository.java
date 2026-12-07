package com.tourledger.payment.adapter.out.persistence;

import com.tourledger.kernel.money.Money;
import com.tourledger.payment.application.port.in.PaymentQueries.SettlementLine;
import com.tourledger.payment.application.port.out.PaymentRepository;
import com.tourledger.payment.domain.model.Payment;
import com.tourledger.payment.domain.model.PaymentStatus;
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
class JdbcPaymentRepository implements PaymentRepository {

    static final RowMapper<Payment> MAPPER = (rs, i) -> Payment.rehydrate(
            rs.getObject("id", UUID.class),
            rs.getString("idempotency_key"),
            rs.getString("request_fingerprint"),
            rs.getObject("booking_id", UUID.class),
            rs.getString("customer_id"),
            Money.ofMinor(rs.getLong("amount_minor"), rs.getString("currency")),
            rs.getString("payment_method_token"),
            rs.getString("correlation_id"),
            rs.getString("causation_id"),
            PaymentStatus.valueOf(rs.getString("status")),
            rs.getString("psp_reference"),
            rs.getString("decline_code"),
            rs.getInt("attempts"),
            rs.getTimestamp("next_attempt_at").toInstant(),
            rs.getString("last_error"),
            instant(rs.getTimestamp("captured_at")),
            instant(rs.getTimestamp("completed_at")),
            rs.getLong("version"));

    private final JdbcClient jdbc;

    JdbcPaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(Payment p) {
        jdbc.sql("""
                        INSERT INTO payment (id, idempotency_key, request_fingerprint, booking_id, customer_id,
                                             amount_minor, currency, payment_method_token, status, attempts,
                                             next_attempt_at, correlation_id, causation_id, version)
                        VALUES (:id, :key, :fingerprint, :bookingId, :customerId, :amount, :currency, :token, :status,
                                :attempts, :next, :correlationId, :causationId, :version)
                        """)
                .param("id", p.id())
                .param("key", p.idempotencyKey())
                .param("fingerprint", p.fingerprint())
                .param("bookingId", p.bookingId())
                .param("customerId", p.customerId())
                .param("amount", p.amount().amountMinor())
                .param("currency", p.amount().currencyCode())
                .param("token", p.paymentMethodToken())
                .param("status", p.status().name())
                .param("attempts", p.attempts())
                .param("next", Timestamp.from(p.nextAttemptAt()))
                .param("correlationId", p.correlationId())
                .param("causationId", p.causationId())
                .param("version", p.version())
                .update();
    }

    @Override
    public void update(Payment p) {
        int rows = jdbc.sql("""
                        UPDATE payment
                           SET status = :status, psp_reference = :pspReference, decline_code = :declineCode,
                               next_attempt_at = :next, last_error = :lastError, captured_at = :capturedAt,
                               completed_at = :completedAt, version = version + 1, updated_at = now()
                         WHERE id = :id AND version = :version
                        """)
                .param("status", p.status().name())
                .param("pspReference", p.pspReference().orElse(null))
                .param("declineCode", p.declineCode().orElse(null))
                .param("next", Timestamp.from(p.nextAttemptAt()))
                .param("lastError", p.lastError().orElse(null))
                .param("capturedAt", p.capturedAt().map(Timestamp::from).orElse(null))
                .param("completedAt", p.completedAt().map(Timestamp::from).orElse(null))
                .param("id", p.id())
                .param("version", p.version())
                .update();
        if (rows != 1) {
            throw new OptimisticLockingFailureException("payment " + p.id() + " was modified concurrently");
        }
    }

    @Override
    public Optional<Payment> findById(UUID id) {
        return jdbc.sql("SELECT * FROM payment WHERE id = :id").param("id", id).query(MAPPER).optional();
    }

    @Override
    public Optional<Payment> findByIdempotencyKey(String key) {
        return jdbc.sql("SELECT * FROM payment WHERE idempotency_key = :key").param("key", key).query(MAPPER).optional();
    }

    @Override
    public List<Payment> findByBooking(UUID bookingId) {
        return jdbc.sql("SELECT * FROM payment WHERE booking_id = :bookingId ORDER BY created_at")
                .param("bookingId", bookingId).query(MAPPER).list();
    }

    @Override
    public Optional<Payment> claim(UUID id, Instant now, Duration lease) {
        return jdbc.sql("""
                        UPDATE payment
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
                        SELECT id FROM payment WHERE status = 'PENDING' AND next_attempt_at <= :now
                        ORDER BY next_attempt_at LIMIT :limit
                        """)
                .param("now", Timestamp.from(now))
                .param("limit", limit)
                .query(UUID.class)
                .list();
    }

    @Override
    public List<Payment> findPendingCreatedBefore(Instant cutoff) {
        return jdbc.sql("SELECT * FROM payment WHERE status = 'PENDING' AND created_at < :cutoff ORDER BY created_at")
                .param("cutoff", Timestamp.from(cutoff))
                .query(MAPPER)
                .list();
    }

    /** A refunded payment still appears as a CHARGE on its capture date: the money did move that day. */
    @Override
    public List<SettlementLine> settlements(Instant from, Instant to) {
        return jdbc.sql("""
                        SELECT 'CHARGE' AS type, id, id AS payment_id, booking_id, psp_reference, amount_minor,
                               currency, captured_at AS settled_at
                          FROM payment
                         WHERE captured_at >= :from AND captured_at < :to
                        UNION ALL
                        SELECT 'REFUND', id, payment_id, booking_id, psp_reference, amount_minor, currency,
                               completed_at
                          FROM refund
                         WHERE status = 'SUCCEEDED' AND completed_at >= :from AND completed_at < :to
                        ORDER BY settled_at, id
                        """)
                .param("from", Timestamp.from(from))
                .param("to", Timestamp.from(to))
                .query((rs, i) -> new SettlementLine(rs.getString("type"), rs.getObject("id", UUID.class),
                        rs.getObject("payment_id", UUID.class), rs.getObject("booking_id", UUID.class),
                        rs.getString("psp_reference"), rs.getLong("amount_minor"), rs.getString("currency").trim(),
                        rs.getTimestamp("settled_at").toInstant()))
                .list();
    }

    static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
