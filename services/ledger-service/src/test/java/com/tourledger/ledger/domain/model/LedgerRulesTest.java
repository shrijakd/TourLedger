package com.tourledger.ledger.domain.model;

import com.tourledger.kernel.money.Money;
import com.tourledger.ledger.domain.model.LedgerRules.CancelledCost;
import com.tourledger.ledger.domain.model.LedgerRules.SupplierCost;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LedgerRulesTest {

    private static final LocalDate DAY = LocalDate.parse("2026-12-06");
    private static final UUID BOOKING = UUID.randomUUID();

    private static Money eur(long minor) {
        return Money.ofMinor(minor, "EUR");
    }

    @Test
    void captureDebitsCashAndCreditsCustomerDeposits() {
        UUID paymentId = UUID.randomUUID();
        JournalEntry e = LedgerRules.paymentCaptured(UUID.randomUUID(), paymentId, BOOKING, eur(100_00), "psp_1", DAY);
        assertThat(e.sourceKey()).isEqualTo("PaymentCaptured:" + paymentId);
        assertThat(e.externalReference()).isEqualTo("psp_1");
        assertThat(e.postings()).containsExactly(
                new Posting(Account.CASH, eur(100_00), null),
                new Posting(Account.CUSTOMER_DEPOSITS, eur(-100_00), null));
    }

    @Test
    void confirmationTurnsDepositIntoRevenueAndBooksOnePayablePerSupplier() {
        JournalEntry e = LedgerRules.bookingConfirmed(UUID.randomUUID(), BOOKING, eur(1_000_00), List.of(
                new SupplierCost("HTL-1", eur(300_00)), new SupplierCost("BUS-1", eur(200_00)),
                new SupplierCost("HTL-1", eur(100_00))), DAY);

        assertThat(e.postings()).containsExactly(
                new Posting(Account.CUSTOMER_DEPOSITS, eur(1_000_00), null),
                new Posting(Account.REVENUE, eur(-1_000_00), null),
                new Posting(Account.COST_OF_SALES, eur(400_00), null),
                new Posting(Account.SUPPLIER_PAYABLE, eur(-400_00), "HTL-1"),
                new Posting(Account.COST_OF_SALES, eur(200_00), null),
                new Posting(Account.SUPPLIER_PAYABLE, eur(-200_00), "BUS-1"));
    }

    @Test
    void supplierCostsInAnotherCurrencyBalanceSeparately() {
        JournalEntry e = LedgerRules.bookingConfirmed(UUID.randomUUID(), BOOKING, eur(500_00), List.of(
                new SupplierCost("GUIDE-CH", Money.ofMinor(150_00, "CHF"))), DAY);
        assertThat(e.postings()).hasSize(4);   // EUR pair + CHF pair, each zero on its own
    }

    @Test
    void refundAndPayoutMoveCashOut() {
        JournalEntry refund = LedgerRules.paymentRefunded(UUID.randomUUID(), UUID.randomUUID(), BOOKING, eur(50_00),
                "psp_rf", DAY);
        assertThat(refund.postings()).extracting(Posting::account)
                .containsExactly(Account.CUSTOMER_DEPOSITS, Account.CASH);

        JournalEntry payout = LedgerRules.supplierPayout(UUID.randomUUID(), "HTL-1", eur(400_00), DAY);
        assertThat(payout.postings()).containsExactly(
                new Posting(Account.SUPPLIER_PAYABLE, eur(400_00), "HTL-1"),
                new Posting(Account.CASH, eur(-400_00), null));
    }

    @Test
    void cancellationReversesRefundedRevenueAndReleasedCostPerSupplier() {
        // sold 1000, hotel cost 300 + 100 (penalty 100 on the first line), coach cost 200 (free): refund 900
        JournalEntry entry = LedgerRules.bookingCancelled(UUID.randomUUID(), BOOKING, eur(900_00), List.of(
                new CancelledCost("HTL-1", eur(300_00), eur(100_00)),
                new CancelledCost("BUS-1", eur(200_00), eur(0)),
                new CancelledCost("HTL-1", eur(100_00), eur(0))), DAY).orElseThrow();

        assertThat(entry.sourceKey()).isEqualTo("BookingCancelled:" + BOOKING);
        assertThat(entry.type()).isEqualTo(EntryType.BOOKING_CANCELLED);
        assertThat(entry.postings()).containsExactly(
                new Posting(Account.REVENUE, eur(900_00), null),
                new Posting(Account.CUSTOMER_DEPOSITS, eur(-900_00), null),
                new Posting(Account.SUPPLIER_PAYABLE, eur(300_00), "HTL-1"),   // 400 owed, 100 penalty stays owed
                new Posting(Account.COST_OF_SALES, eur(-300_00), null),
                new Posting(Account.SUPPLIER_PAYABLE, eur(200_00), "BUS-1"),
                new Posting(Account.COST_OF_SALES, eur(-200_00), null));
    }

    @Test
    void cancellationThatMovesNothingBooksNothing() {
        assertThat(LedgerRules.bookingCancelled(UUID.randomUUID(), BOOKING, eur(0),
                List.of(new CancelledCost("HTL-1", eur(300_00), eur(300_00))), DAY)).isEmpty();
        // a penalty above the cost never turns into a negative release
        assertThat(new CancelledCost("HTL-1", eur(100_00), eur(150_00)).released()).isEqualTo(eur(0));
    }

    @Test
    void unbalancedOrOneSidedEntriesAreRejected() {
        assertThatThrownBy(() -> new JournalEntry(UUID.randomUUID(), "k", EntryType.PAYMENT_CAPTURED, null, null, null,
                DAY, "d", List.of(Posting.debit(Account.CASH, eur(100)), Posting.credit(Account.REVENUE, eur(99)))))
                .isInstanceOf(LedgerRuleViolation.class).hasMessageContaining("does not balance");
        assertThatThrownBy(() -> new JournalEntry(UUID.randomUUID(), "k", EntryType.PAYMENT_CAPTURED, null, null, null,
                DAY, "d", List.of(Posting.debit(Account.CASH, eur(100)))))
                .isInstanceOf(LedgerRuleViolation.class);
        assertThatThrownBy(() -> Posting.credit(Account.SUPPLIER_PAYABLE, eur(100)))
                .isInstanceOf(LedgerRuleViolation.class).hasMessageContaining("supplier");
        assertThatThrownBy(() -> Posting.debit(Account.CASH, eur(-1))).isInstanceOf(LedgerRuleViolation.class);
    }
}
