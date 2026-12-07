package com.tourledger.ledger.domain.model;

import com.tourledger.kernel.money.Money;

import java.util.Objects;

/**
 * One line of an entry. {@code amount} is signed: debit = positive, credit = negative. One signed column (instead
 * of debit/credit columns) makes "the entry balances" a plain {@code SUM(...) = 0}.
 *
 * @param supplierId set for supplier payables (sub-ledger), null otherwise
 */
public record Posting(Account account, Money amount, String supplierId) {

    public Posting {
        Objects.requireNonNull(account, "account");
        Objects.requireNonNull(amount, "amount");
        if (amount.isZero()) {
            throw new LedgerRuleViolation("a posting cannot be zero");
        }
        if (account == Account.SUPPLIER_PAYABLE && (supplierId == null || supplierId.isBlank())) {
            throw new LedgerRuleViolation("a supplier payable posting must name the supplier");
        }
    }

    public static Posting debit(Account account, Money amount) {
        return new Posting(account, requirePositive(amount), null);
    }

    public static Posting credit(Account account, Money amount) {
        return new Posting(account, requirePositive(amount).negate(), null);
    }

    public static Posting debit(Account account, Money amount, String supplierId) {
        return new Posting(account, requirePositive(amount), supplierId);
    }

    public static Posting credit(Account account, Money amount, String supplierId) {
        return new Posting(account, requirePositive(amount).negate(), supplierId);
    }

    public boolean isDebit() {
        return amount.isPositive();
    }

    private static Money requirePositive(Money m) {
        if (!m.isPositive()) {
            throw new LedgerRuleViolation("debit/credit amounts are given positive, got " + m);
        }
        return m;
    }
}
