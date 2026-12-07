package com.tourledger.booking.domain.model;

import com.tourledger.booking.domain.model.CancellationQuote.LinePenalty;
import com.tourledger.booking.domain.model.Ids.LineId;
import com.tourledger.kernel.money.Money;

import java.util.Objects;

/**
 * A customer cancellation of a confirmed booking: why, and the price fixed when it was requested. The quote is
 * stored with the booking, so the refund, the BookingCancelled event and the ledger all use the same numbers even if
 * the saga finishes days later (when the penalties would be higher).
 */
public record Cancellation(String reason, CancellationQuote quote) {

    public Cancellation {
        if (reason == null || reason.isBlank()) {
            throw new DomainRuleViolation("a cancellation needs a reason");
        }
        Objects.requireNonNull(quote, "quote");
    }

    /** What goes back to the customer. Zero when the penalties eat the whole price. */
    public Money customerRefund() {
        return quote.customerRefund();
    }

    public Money penaltyFor(LineId lineId) {
        return quote.lines().stream().filter(p -> p.lineId().equals(lineId)).map(LinePenalty::penalty).findFirst()
                .orElseThrow(() -> new DomainRuleViolation("no penalty quoted for line " + lineId.value()));
    }
}
