package com.tourledger.ledger.domain.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Compares one business date's cash movements in the ledger with the payment side's settlement report, matched by
 * PSP reference. Amounts are signed (charge +, refund −) so a charge booked as a refund is a mismatch too.
 */
public final class Reconciliation {

    private Reconciliation() {
    }

    public enum Status { BALANCED, DISCREPANCIES_FOUND }

    public enum DiscrepancyType { MISSING_IN_LEDGER, MISSING_IN_PAYMENTS, AMOUNT_MISMATCH, TRIAL_BALANCE_NOT_ZERO }

    /** A movement of cash identified by its PSP reference. */
    public record CashMovement(String reference, long signedAmountMinor, String currency) {
    }

    public record Discrepancy(DiscrepancyType type, String reference, String currency, Long ledgerAmountMinor,
                              Long pspAmountMinor) {
    }

    public record Result(Status status, List<Discrepancy> discrepancies) {
    }

    /**
     * @param trialBalance sum of all postings of the date per currency; anything but zero is a discrepancy
     */
    public static Result compare(List<CashMovement> ledger, List<CashMovement> psp, Map<String, Long> trialBalance) {
        List<Discrepancy> found = new ArrayList<>();
        trialBalance.forEach((currency, total) -> {
            if (total != 0) {
                found.add(new Discrepancy(DiscrepancyType.TRIAL_BALANCE_NOT_ZERO, null, currency, total, null));
            }
        });
        Map<String, CashMovement> ledgerByRef = byReference(ledger);
        Map<String, CashMovement> pspByRef = byReference(psp);
        pspByRef.forEach((ref, p) -> {
            CashMovement l = ledgerByRef.get(ref);
            if (l == null) {
                found.add(new Discrepancy(DiscrepancyType.MISSING_IN_LEDGER, ref, p.currency(), null, p.signedAmountMinor()));
            } else if (l.signedAmountMinor() != p.signedAmountMinor() || !l.currency().equals(p.currency())) {
                found.add(new Discrepancy(DiscrepancyType.AMOUNT_MISMATCH, ref, p.currency(), l.signedAmountMinor(),
                        p.signedAmountMinor()));
            }
        });
        ledgerByRef.forEach((ref, l) -> {
            if (!pspByRef.containsKey(ref)) {
                found.add(new Discrepancy(DiscrepancyType.MISSING_IN_PAYMENTS, ref, l.currency(), l.signedAmountMinor(),
                        null));
            }
        });
        return new Result(found.isEmpty() ? Status.BALANCED : Status.DISCREPANCIES_FOUND, List.copyOf(found));
    }

    /** Several movements with one reference (should not happen) are summed, so they still have to match in total. */
    private static Map<String, CashMovement> byReference(List<CashMovement> movements) {
        return movements.stream().collect(Collectors.toMap(CashMovement::reference, Function.identity(),
                (a, b) -> new CashMovement(a.reference(), a.signedAmountMinor() + b.signedAmountMinor(), a.currency()),
                LinkedHashMap::new));
    }
}
