package com.tourledger.ledger.application.port.in;

import com.tourledger.kernel.money.Money;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public interface RunPayoutsUseCase {

    /** Pays every supplier everything we owe them, one payout per supplier and currency. */
    List<PayoutView> runPayouts(LocalDate runDate);

    /** @param valueDate the day the money reaches the supplier: a working day in the supplier's country */
    record PayoutView(UUID payoutId, String supplierId, String supplierCountry, Money amount, LocalDate runDate,
                      LocalDate valueDate, List<UUID> bookingIds) {
    }
}
