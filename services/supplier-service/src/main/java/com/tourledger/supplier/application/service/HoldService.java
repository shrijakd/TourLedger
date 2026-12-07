package com.tourledger.supplier.application.service;

import com.tourledger.supplier.application.port.in.HoldUseCases;
import com.tourledger.supplier.application.port.out.HoldRepository;
import com.tourledger.supplier.application.port.out.InventoryRepository;
import com.tourledger.supplier.domain.model.Hold;
import com.tourledger.supplier.domain.model.HoldNotConfirmableException;
import com.tourledger.supplier.domain.model.HoldStatus;
import com.tourledger.supplier.domain.model.Inventory;
import com.tourledger.supplier.domain.model.InventoryKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * Hold lifecycle. Each public method = one or more short transactions wrapped in {@link ConcurrencyRetry}.
 *
 * <p>Why transactions are opened here (TransactionTemplate) and not with {@code @Transactional}: a retry must
 * start a NEW transaction, which a retry loop inside one {@code @Transactional} method cannot do.
 */
@Service
public class HoldService implements HoldUseCases {

    private static final Logger log = LoggerFactory.getLogger(HoldService.class);

    private final HoldRepository holds;
    private final InventoryRepository inventory;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Duration holdTtl;

    public HoldService(HoldRepository holds, InventoryRepository inventory, TransactionTemplate tx, Clock clock,
                       @Value("${tourledger.supplier.hold-ttl:PT15M}") Duration holdTtl) {
        this.holds = holds;
        this.inventory = inventory;
        this.tx = tx;
        this.clock = clock;
        this.holdTtl = holdTtl;
    }

    @Override
    public HoldResult placeHold(PlaceHoldCommand command) {
        return ConcurrencyRetry.run(() -> tx.execute(status -> doPlaceHold(command)));
    }

    private HoldResult doPlaceHold(PlaceHoldCommand cmd) {
        Optional<Hold> existing = holds.find(cmd.holdKey());
        if (existing.isPresent()) {
            Hold hold = existing.get();
            if (!hold.isTombstone() && !hold.requestHash().equals(cmd.fingerprint())) {
                throw new IdempotencyKeyReuseException(cmd.holdKey());
            }
            return new HoldResult(hold, false); // replay, or the tombstone left by an earlier release
        }

        InventoryKey key = cmd.inventoryKey();
        Optional<Inventory> allotment = inventory.find(key);
        if (allotment.isEmpty() || !allotment.get().canHold(cmd.quantity())) {
            // The rejection is stored under the key too, so a retry gets the same answer (deterministic replay).
            String reason = allotment.isEmpty() ? "PRODUCT_NOT_AVAILABLE" : "SOLD_OUT";
            Hold rejected = Hold.rejected(cmd.holdKey(), cmd.fingerprint(), key, cmd.supplierType(), cmd.quantity(), reason);
            holds.insert(rejected);
            return new HoldResult(rejected, true);
        }

        Inventory inv = allotment.get();
        inv.hold(cmd.quantity());
        inventory.update(inv); // optimistic lock: may throw -> whole TX retried with fresh data
        Hold hold = Hold.held(cmd.holdKey(), cmd.fingerprint(), key, cmd.supplierType(), cmd.quantity(),
                clock.instant().plus(holdTtl));
        holds.insert(hold);    // PK on hold_key: a concurrent duplicate request rolls this TX back -> replay
        return new HoldResult(hold, true);
    }

    @Override
    public Hold confirm(String holdKey) {
        Hold hold = ConcurrencyRetry.run(() -> tx.execute(status -> doConfirm(holdKey)));
        // Thrown AFTER commit so that an expiry detected during confirm is persisted.
        if (hold.status() != HoldStatus.CONFIRMED) {
            throw new HoldNotConfirmableException(holdKey, hold.status());
        }
        return hold;
    }

    private Hold doConfirm(String holdKey) {
        Hold hold = holds.find(holdKey).orElseThrow(() -> new HoldNotFoundException(holdKey));
        if (hold.status() == HoldStatus.CONFIRMED || !hold.status().consumesInventory()) {
            return hold; // idempotent replay, or a definitive "no" handled by the caller
        }
        Inventory inv = inventoryFor(hold);
        if (hold.isExpired(clock.instant())) {
            hold.expire();
            inv.releaseHeld(hold.quantity());
        } else {
            inv.confirmHeld(hold.quantity());
            hold.confirm(confirmationRef(hold));
        }
        inventory.update(inv);
        holds.update(hold);
        return hold;
    }

    @Override
    public Hold release(String holdKey) {
        return ConcurrencyRetry.run(() -> tx.execute(status -> doRelease(holdKey)));
    }

    private Hold doRelease(String holdKey) {
        Optional<Hold> existing = holds.find(holdKey);
        if (existing.isEmpty()) {
            Hold tombstone = Hold.releasedTombstone(holdKey);
            holds.insert(tombstone); // a concurrent PUT may win the race -> DuplicateKey -> retry releases it
            log.info("release for unknown hold {}: tombstone recorded", holdKey);
            return tombstone;
        }
        Hold hold = existing.get();
        if (!hold.status().consumesInventory()) {
            return hold;
        }
        Inventory inv = inventoryFor(hold);
        HoldStatus previous = hold.release();
        if (previous == HoldStatus.HELD) {
            inv.releaseHeld(hold.quantity());
        } else {
            inv.releaseConfirmed(hold.quantity());
        }
        inventory.update(inv);
        holds.update(hold);
        return hold;
    }

    @Override
    public Optional<Hold> find(String holdKey) {
        return holds.find(holdKey);
    }

    @Override
    public int expireDueHolds(int limit) {
        int expired = 0;
        for (String key : holds.findExpiredHoldKeys(clock.instant(), limit)) {
            try {
                if (Boolean.TRUE.equals(ConcurrencyRetry.run(() -> tx.execute(status -> doExpire(key))))) {
                    expired++;
                }
            } catch (RuntimeException e) {
                log.warn("could not expire hold {}: {}", key, e.getMessage());
            }
        }
        return expired;
    }

    private boolean doExpire(String holdKey) {
        Hold hold = holds.find(holdKey).orElseThrow(() -> new HoldNotFoundException(holdKey));
        if (!hold.isExpired(clock.instant())) {
            return false; // confirmed or released in the meantime
        }
        Inventory inv = inventoryFor(hold);
        hold.expire();
        inv.releaseHeld(hold.quantity());
        inventory.update(inv);
        holds.update(hold);
        return true;
    }

    private Inventory inventoryFor(Hold hold) {
        return inventory.find(hold.inventoryKey()).orElseThrow(() ->
                new IllegalStateException("hold " + hold.holdKey() + " references missing inventory " + hold.inventoryKey()));
    }

    private static String confirmationRef(Hold hold) {
        String prefix = hold.inventoryKey().supplierId().replaceAll("[^A-Za-z0-9]", "");
        return prefix.substring(0, Math.min(3, prefix.length())).toUpperCase() + "-"
                + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }
}
