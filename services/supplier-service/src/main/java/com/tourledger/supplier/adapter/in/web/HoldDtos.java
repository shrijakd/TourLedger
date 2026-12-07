package com.tourledger.supplier.adapter.in.web;

import com.tourledger.supplier.domain.model.Hold;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

final class HoldDtos {

    private HoldDtos() {
    }

    record HoldRequest(@NotBlank String supplierId,
                       @NotBlank String supplierType,
                       @NotBlank String productCode,
                       @NotNull LocalDate serviceDate,
                       @Positive @Max(1000) int quantity) {
    }

    /**
     * The hold resource. Business outcomes (HELD, REJECTED, RELEASED...) are reported in {@code status} with
     * HTTP 200/201, so the client can treat ANY 2xx as "the supplier answered definitively" and anything
     * 5xx / timeout as "outcome unknown, retry with the same key".
     */
    record HoldResponse(String holdKey, UUID holdId, String status, String supplierId, String supplierType,
                        String productCode, LocalDate serviceDate, int quantity, String rejectionReason,
                        String confirmationRef, Instant expiresAt) {

        static HoldResponse from(Hold h) {
            var key = h.inventoryKey();
            return new HoldResponse(h.holdKey(), h.holdId(), h.status().name(),
                    key == null ? null : key.supplierId(), h.supplierType(),
                    key == null ? null : key.productCode(), key == null ? null : key.serviceDate(),
                    h.quantity(), h.rejectionReason(), h.confirmationRef(), h.expiresAt());
        }
    }
}
