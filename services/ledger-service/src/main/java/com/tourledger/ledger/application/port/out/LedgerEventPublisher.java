package com.tourledger.ledger.application.port.out;

import com.tourledger.ledger.application.port.in.ReconcileUseCase.ReconciliationReport;
import com.tourledger.ledger.application.port.in.RunPayoutsUseCase.PayoutView;

/** Outbox, MANDATORY transaction: the event exists if and only if the state change committed. */
public interface LedgerEventPublisher {

    void payoutCompleted(PayoutView payout);

    void reconciliationCompleted(ReconciliationReport report);
}
