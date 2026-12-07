package com.tourledger.ledger.application.service;

import com.tourledger.ledger.application.port.in.ReconcileUseCase;
import com.tourledger.ledger.application.port.out.JournalRepository;
import com.tourledger.ledger.application.port.out.LedgerEventPublisher;
import com.tourledger.ledger.application.port.out.ReconciliationRepository;
import com.tourledger.ledger.application.port.out.SettlementSource;
import com.tourledger.ledger.domain.model.Reconciliation;
import com.tourledger.ledger.domain.model.Reconciliation.CashMovement;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Daily reconciliation, two independent checks:
 * <ol>
 *   <li>trial balance: all postings of the date sum to zero per currency (the triggers make this true; checking it
 *       anyway catches a disabled trigger or a restore gone wrong);</li>
 *   <li>three-way match by PSP reference: every charge/refund the payment side settled is in the ledger with the
 *       same signed amount, and nothing is in the ledger that the payment side does not know.</li>
 * </ol>
 * The report is fetched over HTTP BEFORE the transaction starts, so a slow payment-service never holds a connection.
 * If it cannot be fetched the run fails: "could not compare" must never be reported as "balanced".
 */
@Service
class ReconciliationService implements ReconcileUseCase {

    private final SettlementSource settlements;
    private final JournalRepository journal;
    private final ReconciliationRepository runs;
    private final LedgerEventPublisher events;
    private final TransactionTemplate tx;
    private final Clock clock;

    ReconciliationService(SettlementSource settlements, JournalRepository journal, ReconciliationRepository runs,
                          LedgerEventPublisher events, PlatformTransactionManager txManager, Clock clock) {
        this.settlements = settlements;
        this.journal = journal;
        this.runs = runs;
        this.events = events;
        this.tx = new TransactionTemplate(txManager);
        this.clock = clock;
    }

    @Override
    public ReconciliationReport reconcile(LocalDate businessDate) {
        List<CashMovement> psp = settlements.settlements(businessDate);
        return tx.execute(s -> {
            List<CashMovement> ledger = journal.pspCashMovements(businessDate);
            Map<String, Long> trialBalance = journal.trialBalance(businessDate);
            Reconciliation.Result result = Reconciliation.compare(ledger, psp, trialBalance);
            ReconciliationReport report = new ReconciliationReport(UUID.randomUUID(), businessDate, result.status(),
                    ledger.size(), psp.size(), trialBalance, result.discrepancies(), clock.instant());
            runs.save(report);
            events.reconciliationCompleted(report);
            return report;
        });
    }
}
