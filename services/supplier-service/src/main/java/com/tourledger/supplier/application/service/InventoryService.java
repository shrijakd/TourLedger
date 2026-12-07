package com.tourledger.supplier.application.service;

import com.tourledger.supplier.application.port.in.InventoryUseCases;
import com.tourledger.supplier.application.port.out.InventoryRepository;
import com.tourledger.supplier.domain.model.Inventory;
import com.tourledger.supplier.domain.model.InventoryKey;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Service
public class InventoryService implements InventoryUseCases {

    private final InventoryRepository inventory;

    public InventoryService(InventoryRepository inventory) {
        this.inventory = inventory;
    }

    @Override
    @Transactional
    public Inventory setCapacity(InventoryKey key, String supplierType, int capacity) {
        if (capacity < 0) {
            throw new IllegalArgumentException("capacity must be >= 0");
        }
        return inventory.upsertCapacity(key, supplierType, capacity);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Inventory> find(InventoryKey key) {
        return inventory.find(key);
    }
}
