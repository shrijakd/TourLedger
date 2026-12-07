package com.tourledger.supplier.domain.model;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HoldAndInventoryTest {

    private static final InventoryKey KEY = new InventoryKey("HTL-PAR-001", "DBL-STD", LocalDate.of(2027, 5, 3));
    private static final Instant NOW = Instant.parse("2027-04-01T10:00:00Z");

    @Test
    void inventoryMovesUnitsBetweenBucketsAndNeverOversells() {
        Inventory inv = new Inventory(KEY, "HOTEL", 10, 0, 0, 0);

        inv.hold(8);
        assertThat(inv.canHold(3)).isFalse();
        assertThatThrownBy(() -> inv.hold(3)).isInstanceOf(IllegalStateException.class);

        inv.confirmHeld(5);
        inv.releaseHeld(3);
        assertThat(inv.held()).isZero();
        assertThat(inv.confirmed()).isEqualTo(5);
        assertThat(inv.available()).isEqualTo(5);
    }

    @Test
    void inventoryCannotBeBuiltInAnOverbookedState() {
        assertThatThrownBy(() -> new Inventory(KEY, "HOTEL", 10, 6, 5, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void confirmIsIdempotent() {
        Hold hold = Hold.held("k1", "hash", KEY, "HOTEL", 2, NOW.plusSeconds(900));
        hold.confirm("HTL-1");
        hold.confirm("HTL-2"); // replay: keeps the first reference

        assertThat(hold.status()).isEqualTo(HoldStatus.CONFIRMED);
        assertThat(hold.confirmationRef()).isEqualTo("HTL-1");
    }

    @Test
    void releaseReportsWhichBucketToGiveBackAndIsIdempotent() {
        Hold hold = Hold.held("k1", "hash", KEY, "HOTEL", 2, NOW.plusSeconds(900));

        assertThat(hold.release()).isEqualTo(HoldStatus.HELD);
        assertThat(hold.release()).isEqualTo(HoldStatus.RELEASED); // second call: no-op
        assertThat(hold.status()).isEqualTo(HoldStatus.RELEASED);
    }

    @Test
    void expiredOrReleasedHoldsCannotBeConfirmed() {
        Hold hold = Hold.held("k1", "hash", KEY, "HOTEL", 2, NOW.plusSeconds(900));
        assertThat(hold.isExpired(NOW.plusSeconds(899))).isFalse();
        assertThat(hold.isExpired(NOW.plusSeconds(900))).isTrue();

        hold.expire();
        assertThatThrownBy(() -> hold.confirm("X"))
                .isInstanceOf(HoldNotConfirmableException.class)
                .hasMessageContaining("EXPIRED");
    }

    @Test
    void tombstoneHoldsNothing() {
        Hold tombstone = Hold.releasedTombstone("k1");
        assertThat(tombstone.isTombstone()).isTrue();
        assertThat(tombstone.status().consumesInventory()).isFalse();
        assertThat(tombstone.release()).isEqualTo(HoldStatus.RELEASED);
    }
}
