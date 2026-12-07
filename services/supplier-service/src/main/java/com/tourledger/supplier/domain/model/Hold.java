package com.tourledger.supplier.domain.model;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A reservation request identified by the CALLER's key ({@code holdKey}, e.g. {@code <sagaId>:<lineId>}).
 *
 * <p>Keying the resource by the client's idempotency key turns "create hold" into an idempotent
 * {@code PUT /holds/{holdKey}}: retrying after a timeout returns the same hold instead of reserving twice.
 * Confirm and release are idempotent state transitions on that same resource.
 *
 * <p><b>Tombstones.</b> If a release arrives for a key we have never seen (the original hold request is still
 * in flight, or was lost), we record a RELEASED tombstone. If the delayed hold request arrives afterwards it gets
 * the tombstone back and reserves nothing. Without this, the hold would be created after the caller had already
 * given up on it, and that inventory would stay blocked.
 */
public final class Hold {

    private final String holdKey;
    private final UUID holdId;
    private final String requestHash;
    private final InventoryKey inventoryKey;
    private final String supplierType;
    private final int quantity;
    private HoldStatus status;
    private final String rejectionReason;
    private String confirmationRef;
    private final Instant expiresAt;
    private final long version;

    public Hold(String holdKey, UUID holdId, String requestHash, InventoryKey inventoryKey, String supplierType,
                int quantity, HoldStatus status, String rejectionReason, String confirmationRef, Instant expiresAt,
                long version) {
        this.holdKey = Objects.requireNonNull(holdKey, "holdKey");
        this.holdId = Objects.requireNonNull(holdId, "holdId");
        this.requestHash = requestHash;
        this.inventoryKey = inventoryKey;
        this.supplierType = supplierType;
        this.quantity = quantity;
        this.status = Objects.requireNonNull(status, "status");
        this.rejectionReason = rejectionReason;
        this.confirmationRef = confirmationRef;
        this.expiresAt = expiresAt;
        this.version = version;
    }

    public static Hold held(String holdKey, String requestHash, InventoryKey key, String supplierType, int quantity,
                            Instant expiresAt) {
        return new Hold(holdKey, UUID.randomUUID(), requestHash, key, supplierType, quantity, HoldStatus.HELD,
                null, null, expiresAt, 0);
    }

    public static Hold rejected(String holdKey, String requestHash, InventoryKey key, String supplierType, int quantity,
                                String reason) {
        return new Hold(holdKey, UUID.randomUUID(), requestHash, key, supplierType, quantity, HoldStatus.REJECTED,
                reason, null, null, 0);
    }

    public static Hold releasedTombstone(String holdKey) {
        return new Hold(holdKey, UUID.randomUUID(), null, null, null, 0, HoldStatus.RELEASED,
                "RELEASED_BEFORE_HOLD", null, null, 0);
    }

    public boolean isExpired(Instant now) {
        return status == HoldStatus.HELD && expiresAt != null && !now.isBefore(expiresAt);
    }

    public boolean isTombstone() {
        return inventoryKey == null;
    }

    /** HELD → CONFIRMED. Re-confirming a CONFIRMED hold is a no-op (idempotent). */
    public void confirm(String confirmationRef) {
        if (status == HoldStatus.CONFIRMED) {
            return;
        }
        if (status != HoldStatus.HELD) {
            throw new HoldNotConfirmableException(holdKey, status);
        }
        this.status = HoldStatus.CONFIRMED;
        this.confirmationRef = confirmationRef;
    }

    /**
     * HELD/CONFIRMED → RELEASED. Returns the status it had, so the caller knows which inventory bucket to give back.
     * Releasing anything else is a no-op.
     */
    public HoldStatus release() {
        HoldStatus previous = status;
        if (status.consumesInventory()) {
            this.status = HoldStatus.RELEASED;
        }
        return previous;
    }

    public void expire() {
        if (status != HoldStatus.HELD) {
            throw new IllegalStateException("only HELD holds expire, " + holdKey + " is " + status);
        }
        this.status = HoldStatus.EXPIRED;
    }

    public String holdKey() {
        return holdKey;
    }

    public UUID holdId() {
        return holdId;
    }

    public String requestHash() {
        return requestHash;
    }

    public InventoryKey inventoryKey() {
        return inventoryKey;
    }

    public String supplierType() {
        return supplierType;
    }

    public int quantity() {
        return quantity;
    }

    public HoldStatus status() {
        return status;
    }

    public String rejectionReason() {
        return rejectionReason;
    }

    public String confirmationRef() {
        return confirmationRef;
    }

    public Instant expiresAt() {
        return expiresAt;
    }

    public long version() {
        return version;
    }
}
