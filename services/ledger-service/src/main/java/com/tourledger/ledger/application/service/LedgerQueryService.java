package com.tourledger.ledger.application.service;

import com.tourledger.ledger.application.port.in.LedgerQueries;
import com.tourledger.ledger.application.port.in.ReconcileUseCase.ReconciliationReport;
import com.tourledger.ledger.application.port.in.RunPayoutsUseCase.PayoutView;
import com.tourledger.ledger.application.port.out.JournalRepository;
import com.tourledger.ledger.application.port.out.PayablesRepository;
import com.tourledger.ledger.application.port.out.ReconciliationRepository;
import com.tourledger.ledger.domain.model.JournalEntry;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
@Transactional(readOnly = true)
class LedgerQueryService implements LedgerQueries {

    private final JournalRepository journal;
    private final PayablesRepository payables;
    private final ReconciliationRepository runs;

    LedgerQueryService(JournalRepository journal, PayablesRepository payables, ReconciliationRepository runs) {
        this.journal = journal;
        this.payables = payables;
        this.runs = runs;
    }

    @Override
    public List<AccountBalance> balances() {
        return journal.balances();
    }

    @Override
    public List<JournalEntry> entriesOfBooking(UUID bookingId) {
        return journal.findByBooking(bookingId);
    }

    @Override
    public Map<String, Long> trialBalance(LocalDate date) {
        return journal.trialBalance(date);
    }

    @Override
    public List<SupplierPayable> payables() {
        return payables.payables();
    }

    @Override
    public List<PayoutView> payouts(String supplierId) {
        return payables.payouts(supplierId);
    }

    @Override
    public Optional<ReconciliationReport> latestReconciliation(LocalDate businessDate) {
        return runs.findLatest(businessDate);
    }
}
