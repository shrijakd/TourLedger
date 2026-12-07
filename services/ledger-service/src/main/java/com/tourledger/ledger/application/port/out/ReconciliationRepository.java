package com.tourledger.ledger.application.port.out;

import com.tourledger.ledger.application.port.in.ReconcileUseCase.ReconciliationReport;

import java.time.LocalDate;
import java.util.Optional;

public interface ReconciliationRepository {

    void save(ReconciliationReport report);

    Optional<ReconciliationReport> findLatest(LocalDate businessDate);
}
