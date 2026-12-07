package com.tourledger.supplier.domain.model;

/**
 * <pre>
 * HELD ──► CONFIRMED ──► RELEASED
 *   │                      ▲
 *   ├──────────────────────┘
 *   └──► EXPIRED        (TTL passed before confirmation)
 * REJECTED              (created already refused: sold out / unknown product)
 * RELEASED tombstone    (release arrived before, or instead of, the hold request)
 * </pre>
 */
public enum HoldStatus {
    HELD,
    CONFIRMED,
    RELEASED,
    EXPIRED,
    REJECTED;

    /** True if this hold currently consumes inventory. */
    public boolean consumesInventory() {
        return this == HELD || this == CONFIRMED;
    }
}
