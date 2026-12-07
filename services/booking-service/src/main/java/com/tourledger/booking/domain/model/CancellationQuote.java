package com.tourledger.booking.domain.model;

import com.tourledger.booking.domain.model.Ids.LineId;
import com.tourledger.kernel.money.Money;

import java.time.LocalDate;
import java.util.List;

/**
 * What cancelling a confirmed booking on a given day would cost. Penalties are passed through to the customer at
 * cost, so {@code customerRefund = totalSellPrice - supplierPenalty} (never below zero).
 */
public record CancellationQuote(LocalDate cancellationDate, List<LinePenalty> lines, Money supplierPenalty,
                                Money customerRefund) {

    public record LinePenalty(LineId lineId, LocalDate freeCancellationDeadline, Money penalty) {
    }
}
