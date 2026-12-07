package com.tourledger.ledger.domain.model;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * An immutable, balanced set of postings. {@code sourceKey} is the business identity of the fact it records
 * (e.g. {@code PaymentCaptured:<paymentId>}): recording the same fact twice is impossible, whatever the eventId.
 *
 * @param externalReference PSP reference for cash movements (reconciliation key), null otherwise
 */
public record JournalEntry(UUID id, String sourceKey, EntryType type, UUID sourceEventId, UUID bookingId,
                           String externalReference, LocalDate businessDate, String description,
                           List<Posting> postings) {

    public JournalEntry {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(sourceKey, "sourceKey");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(businessDate, "businessDate");
        Objects.requireNonNull(description, "description");
        postings = List.copyOf(postings);
        if (postings.size() < 2) {
            throw new LedgerRuleViolation("entry " + sourceKey + " needs at least two postings");
        }
        Map<String, Long> totals = totalsByCurrency(postings);
        totals.forEach((currency, total) -> {
            if (total != 0) {
                throw new LedgerRuleViolation("entry " + sourceKey + " does not balance in " + currency + ": " + total);
            }
        });
    }

    private static Map<String, Long> totalsByCurrency(List<Posting> postings) {
        return postings.stream().collect(Collectors.groupingBy(p -> p.amount().currencyCode(),
                Collectors.summingLong(p -> p.amount().amountMinor())));
    }
}
