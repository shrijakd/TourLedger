package com.tourledger.supplier.domain.model;

import java.util.Objects;

/**
 * Allotment of one product on one day. {@code available = capacity - held - confirmed}.
 *
 * <p>Concurrency: {@code version} is checked by the persistence adapter
 * ({@code UPDATE ... WHERE version = ?}). Two requests racing for the last room both read version 7; the first
 * write moves it to 8, the second write matches zero rows and is retried against fresh data, where it sees
 * the room is gone. A database CHECK constraint ({@code held + confirmed <= capacity}) is the last line of defence.
 */
public final class Inventory {

    private final InventoryKey key;
    private final String supplierType;
    private final int capacity;
    private int held;
    private int confirmed;
    private final long version;

    public Inventory(InventoryKey key, String supplierType, int capacity, int held, int confirmed, long version) {
        this.key = Objects.requireNonNull(key, "key");
        this.supplierType = supplierType;
        if (capacity < 0 || held < 0 || confirmed < 0 || held + confirmed > capacity) {
            throw new IllegalArgumentException("inconsistent inventory " + key);
        }
        this.capacity = capacity;
        this.held = held;
        this.confirmed = confirmed;
        this.version = version;
    }

    public int available() {
        return capacity - held - confirmed;
    }

    public boolean canHold(int quantity) {
        return quantity > 0 && quantity <= available();
    }

    public void hold(int quantity) {
        if (!canHold(quantity)) {
            throw new IllegalStateException("only %d of %s available, %d requested".formatted(available(), key, quantity));
        }
        held += quantity;
    }

    /** A held quantity becomes confirmed (sold). */
    public void confirmHeld(int quantity) {
        requireAtMost(quantity, held, "held");
        held -= quantity;
        confirmed += quantity;
    }

    public void releaseHeld(int quantity) {
        requireAtMost(quantity, held, "held");
        held -= quantity;
    }

    public void releaseConfirmed(int quantity) {
        requireAtMost(quantity, confirmed, "confirmed");
        confirmed -= quantity;
    }

    private void requireAtMost(int quantity, int current, String bucket) {
        if (quantity <= 0 || quantity > current) {
            throw new IllegalStateException("cannot move %d units out of %s=%d for %s".formatted(quantity, bucket, current, key));
        }
    }

    public InventoryKey key() {
        return key;
    }

    public String supplierType() {
        return supplierType;
    }

    public int capacity() {
        return capacity;
    }

    public int held() {
        return held;
    }

    public int confirmed() {
        return confirmed;
    }

    public long version() {
        return version;
    }
}
