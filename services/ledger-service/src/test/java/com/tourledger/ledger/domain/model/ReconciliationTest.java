package com.tourledger.ledger.domain.model;

import com.tourledger.ledger.domain.model.Reconciliation.CashMovement;
import com.tourledger.ledger.domain.model.Reconciliation.Discrepancy;
import com.tourledger.ledger.domain.model.Reconciliation.DiscrepancyType;
import com.tourledger.ledger.domain.model.Reconciliation.Result;
import com.tourledger.ledger.domain.model.Reconciliation.Status;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ReconciliationTest {

    @Test
    void matchingMovementsBalance() {
        Result r = Reconciliation.compare(
                List.of(new CashMovement("ch_1", 100, "EUR"), new CashMovement("rf_1", -40, "EUR")),
                List.of(new CashMovement("rf_1", -40, "EUR"), new CashMovement("ch_1", 100, "EUR")),
                Map.of("EUR", 0L));
        assertThat(r.status()).isEqualTo(Status.BALANCED);
        assertThat(r.discrepancies()).isEmpty();
    }

    @Test
    void reportsEveryKindOfDifference() {
        Result r = Reconciliation.compare(
                List.of(new CashMovement("ch_ok", 100, "EUR"), new CashMovement("ch_amount", 200, "EUR"),
                        new CashMovement("ch_only_ledger", 400, "EUR"), new CashMovement("rf_sign", 50, "EUR")),
                List.of(new CashMovement("ch_ok", 100, "EUR"), new CashMovement("ch_amount", 250, "EUR"),
                        new CashMovement("ch_only_psp", 300, "EUR"), new CashMovement("rf_sign", -50, "EUR")),
                Map.of("EUR", 0L, "CHF", 7L));

        assertThat(r.status()).isEqualTo(Status.DISCREPANCIES_FOUND);
        assertThat(r.discrepancies()).containsExactlyInAnyOrder(
                new Discrepancy(DiscrepancyType.TRIAL_BALANCE_NOT_ZERO, null, "CHF", 7L, null),
                new Discrepancy(DiscrepancyType.AMOUNT_MISMATCH, "ch_amount", "EUR", 200L, 250L),
                new Discrepancy(DiscrepancyType.MISSING_IN_LEDGER, "ch_only_psp", "EUR", null, 300L),
                new Discrepancy(DiscrepancyType.MISSING_IN_PAYMENTS, "ch_only_ledger", "EUR", 400L, null),
                new Discrepancy(DiscrepancyType.AMOUNT_MISMATCH, "rf_sign", "EUR", 50L, -50L));
    }
}
