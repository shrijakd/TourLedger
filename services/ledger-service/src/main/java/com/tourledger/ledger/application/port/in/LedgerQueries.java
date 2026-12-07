package com.tourledger.ledger.application.port.in;

import com.tourledger.ledger.application.port.in.ReconcileUseCase.ReconciliationReport;
import com.tourledger.ledger.application.port.in.RunPayoutsUseCase.PayoutView;
import com.tourledger.ledger.domain.model.JournalEntry;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public interface LedgerQueries {

    /** Balance per account and currency (signed: debit positive). */
    List<AccountBalance> balances();

    List<JournalEntry> entriesOfBooking(UUID bookingId);

    /** Sum of all postings per currency, for one business date or (date null) for all time. Always zero. */
    Map<String, Long> trialBalance(LocalDate date);

    List<SupplierPayable> payables();

    List<PayoutView> payouts(String supplierId);

    Optional<ReconciliationReport> latestReconciliation(LocalDate businessDate);

    record AccountBalance(String code, String name, String type, String currency, long balanceMinor) {
    }

    record SupplierPayable(String supplierId, String country, String currency, long unpaidMinor, int bookings) {
    }
}
