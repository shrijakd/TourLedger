package com.tourledger.supplier.adapter.out.persistence;

import com.tourledger.supplier.application.port.out.HoldRepository;
import com.tourledger.supplier.domain.model.Hold;
import com.tourledger.supplier.domain.model.HoldStatus;
import com.tourledger.supplier.domain.model.InventoryKey;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
class JdbcHoldRepository implements HoldRepository {

    private static final RowMapper<Hold> MAPPER = (rs, i) -> {
        String supplierId = rs.getString("supplier_id");
        InventoryKey key = supplierId == null ? null
                : new InventoryKey(supplierId, rs.getString("product_code"), rs.getObject("service_date", LocalDate.class));
        Timestamp expires = rs.getTimestamp("expires_at");
        return new Hold(rs.getString("hold_key"), rs.getObject("hold_id", UUID.class), rs.getString("request_hash"),
                key, rs.getString("supplier_type"), rs.getInt("quantity"), HoldStatus.valueOf(rs.getString("status")),
                rs.getString("rejection_reason"), rs.getString("confirmation_ref"),
                expires == null ? null : expires.toInstant(), rs.getLong("version"));
    };

    private final JdbcClient jdbc;

    JdbcHoldRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Hold> find(String holdKey) {
        return jdbc.sql("SELECT * FROM hold WHERE hold_key = :key").param("key", holdKey).query(MAPPER).optional();
    }

    @Override
    public void insert(Hold hold) {
        InventoryKey key = hold.inventoryKey();
        jdbc.sql("""
                        INSERT INTO hold (hold_key, hold_id, request_hash, supplier_id, product_code, service_date,
                                          supplier_type, quantity, status, rejection_reason, confirmation_ref, expires_at)
                        VALUES (:holdKey, :holdId, :requestHash, :supplierId, :productCode, :serviceDate,
                                :supplierType, :quantity, :status, :rejectionReason, :confirmationRef, :expiresAt)
                        """)
                .param("holdKey", hold.holdKey())
                .param("holdId", hold.holdId())
                .param("requestHash", hold.requestHash())
                .param("supplierId", key == null ? null : key.supplierId())
                .param("productCode", key == null ? null : key.productCode())
                .param("serviceDate", key == null ? null : key.serviceDate())
                .param("supplierType", hold.supplierType())
                .param("quantity", hold.quantity())
                .param("status", hold.status().name())
                .param("rejectionReason", hold.rejectionReason())
                .param("confirmationRef", hold.confirmationRef())
                .param("expiresAt", toTimestamp(hold.expiresAt()))
                .update();
    }

    @Override
    public void update(Hold hold) {
        int rows = jdbc.sql("""
                        UPDATE hold SET status = :status, confirmation_ref = :confirmationRef,
                                        version = version + 1, updated_at = now()
                         WHERE hold_key = :holdKey AND version = :version
                        """)
                .param("status", hold.status().name())
                .param("confirmationRef", hold.confirmationRef())
                .param("holdKey", hold.holdKey())
                .param("version", hold.version())
                .update();
        if (rows == 0) {
            throw new OptimisticLockingFailureException("hold " + hold.holdKey() + " was modified concurrently");
        }
    }

    @Override
    public List<String> findExpiredHoldKeys(Instant now, int limit) {
        return jdbc.sql("""
                        SELECT hold_key FROM hold
                         WHERE status = 'HELD' AND expires_at <= :now
                         ORDER BY expires_at
                         LIMIT :limit
                        """)
                .param("now", toTimestamp(now))
                .param("limit", limit)
                .query(String.class)
                .list();
    }

    private static Timestamp toTimestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }
}
