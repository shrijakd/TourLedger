package com.tourledger.supplier.application.port.in;

import com.tourledger.supplier.domain.model.Inventory;
import com.tourledger.supplier.domain.model.InventoryKey;

import java.util.Optional;

/** Driving port for allotment management (used by admins, demos and load-test seeding). */
public interface InventoryUseCases {

    /** Creates or resizes an allotment. Shrinking below what is already held/confirmed is refused. */
    Inventory setCapacity(InventoryKey key, String supplierType, int capacity);

    Optional<Inventory> find(InventoryKey key);
}
