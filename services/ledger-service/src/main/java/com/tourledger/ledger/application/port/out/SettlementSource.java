package com.tourledger.ledger.application.port.out;

import com.tourledger.ledger.domain.model.Reconciliation.CashMovement;

import java.time.LocalDate;
import java.util.List;

/** The payment side's view of a business date (payment-service settlement report; in production, the PSP's file). */
public interface SettlementSource {

    /** @throws SettlementSourceUnavailableException if the report cannot be fetched (never reconcile on a guess) */
    List<CashMovement> settlements(LocalDate businessDate);

    class SettlementSourceUnavailableException extends RuntimeException {
        public SettlementSourceUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
