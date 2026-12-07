package com.tourledger.booking.domain.model;

import com.tourledger.booking.domain.model.Ids.SegmentId;
import com.tourledger.kernel.money.Money;

import java.time.LocalDate;
import java.util.Objects;

/** What the caller asks for when creating a booking: one supplier service. Becomes a {@link BookingLine}. */
public record LineRequest(
        SegmentId segmentId,
        SupplierType supplierType,
        String supplierId,
        String productCode,
        LocalDate serviceDate,
        int quantity,
        Money unitCost,
        Money unitSellPrice,
        CancellationPolicy cancellationPolicy) {

    public LineRequest {
        Objects.requireNonNull(segmentId, "segmentId");
        Objects.requireNonNull(supplierType, "supplierType");
        Objects.requireNonNull(serviceDate, "serviceDate");
        Objects.requireNonNull(unitCost, "unitCost");
        Objects.requireNonNull(unitSellPrice, "unitSellPrice");
        Objects.requireNonNull(cancellationPolicy, "cancellationPolicy");
        if (supplierId == null || supplierId.isBlank()) {
            throw new DomainRuleViolation("supplierId must not be blank");
        }
        if (productCode == null || productCode.isBlank()) {
            throw new DomainRuleViolation("productCode must not be blank");
        }
        if (quantity <= 0) {
            throw new DomainRuleViolation("quantity must be positive");
        }
        if (unitCost.isNegative() || unitSellPrice.isNegative()) {
            throw new DomainRuleViolation("prices must not be negative");
        }
    }
}
