package com.tourledger.supplier.application.port.out;

import com.tourledger.supplier.domain.model.Inventory;
import com.tourledger.supplier.domain.model.InventoryKey;

import java.util.Optional;

public interface InventoryRepository {

    Optional<Inventory> find(InventoryKey key);

    /**
     * Persists held/confirmed counters if, and only if, the stored version still equals {@code inventory.version()}.
     *
     * @throws org.springframework.dao.OptimisticLockingFailureException if someone else updated it first
     */
    void update(Inventory inventory);

    /**
     * Inserts or changes capacity.
     *
     * @throws org.springframework.dao.DataIntegrityViolationException if capacity would drop below held + confirmed
     */
    Inventory upsertCapacity(InventoryKey key, String supplierType, int capacity);
}
