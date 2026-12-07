package com.tourledger.supplier.application.port.in;

import com.tourledger.supplier.domain.model.Hold;
import com.tourledger.supplier.domain.model.InventoryKey;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Optional;

/** Driving port: everything a booking engine can do with a supplier hold. All operations are idempotent. */
public interface HoldUseCases {

    HoldResult placeHold(PlaceHoldCommand command);

    /** @throws com.tourledger.supplier.domain.model.HoldNotConfirmableException if expired/released/rejected */
    Hold confirm(String holdKey);

    /** Releases a hold, or records a tombstone if the key is unknown. Always succeeds. */
    Hold release(String holdKey);

    Optional<Hold> find(String holdKey);

    /** Expires HELD holds whose TTL has passed and gives their inventory back. Returns how many were expired. */
    int expireDueHolds(int limit);

    record PlaceHoldCommand(String holdKey, String supplierId, String supplierType, String productCode,
                            LocalDate serviceDate, int quantity) {

        public InventoryKey inventoryKey() {
            return new InventoryKey(supplierId, productCode, serviceDate);
        }

        /**
         * Fingerprint of the request body. Same key + different body is a client bug (key reuse), so it is
         * rejected (422) instead of silently returning a hold for something else.
         */
        public String fingerprint() {
            String canonical = String.join("|", supplierId, supplierType, productCode, serviceDate.toString(),
                    Integer.toString(quantity));
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
                return HexFormat.of().formatHex(digest);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** {@code created=false} means this was an idempotent replay of an earlier request with the same key. */
    record HoldResult(Hold hold, boolean created) {
    }
}
