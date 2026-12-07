package com.tourledger.supplier.adapter.out.persistence;

import com.tourledger.supplier.application.port.out.InventoryRepository;
import com.tourledger.supplier.domain.model.Inventory;
import com.tourledger.supplier.domain.model.InventoryKey;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Optional;

/**
 * Plain SQL via JdbcClient: the optimistic lock is visible right in the UPDATE statement, with no ORM
 * dirty-checking in between. See ADR-0010.
 */
@Repository
class JdbcInventoryRepository implements InventoryRepository {

    private static final RowMapper<Inventory> MAPPER = (rs, i) -> new Inventory(
            new InventoryKey(rs.getString("supplier_id"), rs.getString("product_code"),
                    rs.getObject("service_date", LocalDate.class)),
            rs.getString("supplier_type"), rs.getInt("capacity"), rs.getInt("held"), rs.getInt("confirmed"),
            rs.getLong("version"));

    private final JdbcClient jdbc;

    JdbcInventoryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Inventory> find(InventoryKey key) {
        return jdbc.sql("""
                        SELECT * FROM inventory
                        WHERE supplier_id = :supplierId AND product_code = :productCode AND service_date = :serviceDate
                        """)
                .param("supplierId", key.supplierId())
                .param("productCode", key.productCode())
                .param("serviceDate", key.serviceDate())
                .query(MAPPER)
                .optional();
    }

    @Override
    public void update(Inventory inventory) {
        int rows = jdbc.sql("""
                        UPDATE inventory
                           SET held = :held, confirmed = :confirmed, version = version + 1, updated_at = now()
                         WHERE supplier_id = :supplierId AND product_code = :productCode AND service_date = :serviceDate
                           AND version = :version
                        """)
                .param("held", inventory.held())
                .param("confirmed", inventory.confirmed())
                .param("supplierId", inventory.key().supplierId())
                .param("productCode", inventory.key().productCode())
                .param("serviceDate", inventory.key().serviceDate())
                .param("version", inventory.version())
                .update();
        if (rows == 0) {
            throw new OptimisticLockingFailureException("inventory " + inventory.key() + " was modified concurrently");
        }
    }

    @Override
    public Inventory upsertCapacity(InventoryKey key, String supplierType, int capacity) {
        return jdbc.sql("""
                        INSERT INTO inventory (supplier_id, product_code, service_date, supplier_type, capacity)
                        VALUES (:supplierId, :productCode, :serviceDate, :supplierType, :capacity)
                        ON CONFLICT (supplier_id, product_code, service_date)
                        DO UPDATE SET capacity = EXCLUDED.capacity, supplier_type = EXCLUDED.supplier_type,
                                      version = inventory.version + 1, updated_at = now()
                        RETURNING *
                        """)
                .param("supplierId", key.supplierId())
                .param("productCode", key.productCode())
                .param("serviceDate", key.serviceDate())
                .param("supplierType", supplierType)
                .param("capacity", capacity)
                .query(MAPPER)
                .single();
    }
}
