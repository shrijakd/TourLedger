package com.tourledger.ledger.application.port.out;

import com.tourledger.kernel.money.Money;
import com.tourledger.ledger.application.port.in.LedgerQueries.SupplierPayable;
import com.tourledger.ledger.application.port.in.RunPayoutsUseCase.PayoutView;

import java.util.List;
import java.util.UUID;

/** The supplier sub-ledger behind account 2000: what we owe whom, per booking, and how it was paid. */
public interface PayablesRepository {

    /** Keeps the last known country; a null country never overwrites a known one. */
    void upsertSupplier(String supplierId, String country);

    void addObligation(UUID bookingId, String supplierId, Money amount, UUID journalEntryId);

    /**
     * A cancellation reduces what we owe: stored as a NEGATIVE obligation ({@code -released}) next to the original,
     * so the history stays (nothing is updated) and payouts pay the net. If the original was already paid out, the
     * negative amount is set off against the supplier's next payout.
     */
    void addCancellationAdjustment(UUID bookingId, String supplierId, Money released, UUID journalEntryId);

    /**
     * Serialises payout runs across instances (transaction-scoped advisory lock): two runs at once would pay the same
     * obligations twice.
     */
    void lockPayoutRun();

    List<UnpaidObligation> unpaidObligations();

    void insertPayout(PayoutView payout, UUID journalEntryId);

    /** @return obligations actually marked, positive and negative (a concurrent run may have taken some) */
    int markPaid(String supplierId, String currency, List<UUID> bookingIds, UUID payoutId);

    List<SupplierPayable> payables();

    List<PayoutView> payouts(String supplierId);

    record UnpaidObligation(UUID bookingId, String supplierId, String supplierCountry, Money amount) {
    }
}
