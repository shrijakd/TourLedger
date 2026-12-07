package com.tourledger.ledger.application.port.out;

import com.tourledger.ledger.application.port.in.LedgerQueries.AccountBalance;
import com.tourledger.ledger.domain.model.JournalEntry;
import com.tourledger.ledger.domain.model.Reconciliation.CashMovement;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public interface JournalRepository {

    /** @return false (and writes nothing) if an entry with the same source key exists: the fact is already booked */
    boolean append(JournalEntry entry);

    List<JournalEntry> findByBooking(UUID bookingId);

    List<AccountBalance> balances();

    Map<String, Long> trialBalance(LocalDate date);

    /** Cash postings of PSP-referenced entries (captures +, refunds −) booked on {@code date}. */
    List<CashMovement> pspCashMovements(LocalDate date);
}
