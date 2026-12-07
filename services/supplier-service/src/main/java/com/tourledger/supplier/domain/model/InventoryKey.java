package com.tourledger.supplier.domain.model;

import java.time.LocalDate;
import java.util.Objects;

/** Identifies one sellable unit-day: e.g. hotel HTL-PAR-001, product DBL-STD, night of 2027-05-03. */
public record InventoryKey(String supplierId, String productCode, LocalDate serviceDate) {

    public InventoryKey {
        Objects.requireNonNull(serviceDate, "serviceDate");
        if (supplierId == null || supplierId.isBlank() || productCode == null || productCode.isBlank()) {
            throw new IllegalArgumentException("supplierId and productCode are required");
        }
    }
}
