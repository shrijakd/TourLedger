package com.tourledger.booking.adapter.out.persistence;

import com.tourledger.booking.application.port.out.SagaRepository;
import com.tourledger.booking.application.saga.SagaInstance;
import com.tourledger.booking.application.saga.SagaStatus;
import com.tourledger.booking.domain.model.Ids.BookingId;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
class JdbcSagaRepository implements SagaRepository {

    private static final RowMapper<SagaInstance> MAPPER = (rs, i) -> new SagaInstance(
            rs.getObject("saga_id", UUID.class),
            new BookingId(rs.getObject("booking_id", UUID.class)),
            SagaStatus.valueOf(rs.getString("status")),
            rs.getInt("attempt"),
            rs.getTimestamp("next_attempt_at").toInstant(),
            rs.getTimestamp("deadline_at").toInstant(),
            rs.getString("last_error"),
            rs.getString("compensation_reason"),
            rs.getLong("version"),
            rs.getTimestamp("created_at").toInstant());

    private final JdbcClient jdbc;

    JdbcSagaRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(SagaInstance s) {
        jdbc.sql("""
                        INSERT INTO saga_instance (saga_id, booking_id, status, attempt, next_attempt_at, deadline_at,
                                                   last_error, compensation_reason, version, created_at)
                        VALUES (:sagaId, :bookingId, :status, :attempt, :next, :deadline, :lastError, :reason, :version,
                                :createdAt)
                        """)
                .param("sagaId", s.sagaId())
                .param("bookingId", s.bookingId().value())
                .param("status", s.status().name())
                .param("attempt", s.attempt())
                .param("next", Timestamp.from(s.nextAttemptAt()))
                .param("deadline", Timestamp.from(s.deadlineAt()))
                .param("lastError", s.lastError())
                .param("reason", s.compensationReason())
                .param("version", s.version())
                .param("createdAt", Timestamp.from(s.startedAt()))
                .update();
    }

    @Override
    public Optional<SagaInstance> find(UUID sagaId) {
        return jdbc.sql("SELECT * FROM saga_instance WHERE saga_id = :id").param("id", sagaId).query(MAPPER).optional();
    }

    @Override
    public Optional<SagaInstance> findByBooking(BookingId bookingId) {
        return jdbc.sql("SELECT * FROM saga_instance WHERE booking_id = :id")
                .param("id", bookingId.value()).query(MAPPER).optional();
    }

    @Override
    public void update(SagaInstance s) {
        int rows = jdbc.sql("""
                        UPDATE saga_instance
                           SET status = :status, attempt = :attempt, next_attempt_at = :next, last_error = :lastError,
                               compensation_reason = :reason, version = version + 1, updated_at = now()
                         WHERE saga_id = :sagaId AND version = :version
                        """)
                .param("status", s.status().name())
                .param("attempt", s.attempt())
                .param("next", Timestamp.from(s.nextAttemptAt()))
                .param("lastError", s.lastError())
                .param("reason", s.compensationReason())
                .param("sagaId", s.sagaId())
                .param("version", s.version())
                .update();
        if (rows == 0) {
            throw new OptimisticLockingFailureException("saga " + s.sagaId() + " was modified concurrently");
        }
    }

    /**
     * SKIP LOCKED makes concurrent pollers (several booking-service pods) skip rows another poller is claiming
     * right now, instead of blocking on them or claiming them twice. Bumping {@code version} fences off a stale
     * runner whose lease expired: its next optimistic update fails and it steps back.
     */
    @Override
    @Transactional
    public List<UUID> claimDue(Instant now, Instant leaseUntil, int limit) {
        return jdbc.sql("""
                        UPDATE saga_instance
                           SET next_attempt_at = :leaseUntil, version = version + 1, updated_at = now()
                         WHERE saga_id IN (
                               SELECT saga_id FROM saga_instance
                                WHERE status IN ('STARTED', 'RESERVING', 'CHARGING', 'CONFIRMING', 'COMPENSATING', 'CANCELLING')
                                  AND next_attempt_at <= :now
                                ORDER BY next_attempt_at
                                LIMIT :limit
                                FOR UPDATE SKIP LOCKED)
                        RETURNING saga_id
                        """)
                .param("leaseUntil", Timestamp.from(leaseUntil))
                .param("now", Timestamp.from(now))
                .param("limit", limit)
                .query(UUID.class)
                .list();
    }

    @Override
    public List<SagaInstance> findByStatus(SagaStatus status, int limit) {
        return jdbc.sql("SELECT * FROM saga_instance WHERE status = :status ORDER BY updated_at LIMIT :limit")
                .param("status", status.name())
                .param("limit", limit)
                .query(MAPPER)
                .list();
    }
}
