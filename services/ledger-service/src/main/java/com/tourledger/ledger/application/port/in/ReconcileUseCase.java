package com.tourledger.ledger.application.port.in;

import com.tourledger.ledger.domain.model.Reconciliation.Discrepancy;
import com.tourledger.ledger.domain.model.Reconciliation.Status;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public interface ReconcileUseCase {

    /** Compares the ledger's cash movements of {@code businessDate} with payment-service's settlement report. */
    ReconciliationReport reconcile(LocalDate businessDate);

    record ReconciliationReport(UUID runId, LocalDate businessDate, Status status, int ledgerMovements,
                                int pspMovements, Map<String, Long> trialBalance, List<Discrepancy> discrepancies,
                                Instant completedAt) {
    }
}
