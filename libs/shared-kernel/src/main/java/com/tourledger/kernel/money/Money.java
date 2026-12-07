package com.tourledger.kernel.money;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Currency;
import java.util.Objects;

/**
 * Immutable monetary amount stored as an exact integer count of the currency's minor unit
 * (cents for EUR, fils for KWD has 3 decimals, yen has 0).
 *
 * <p>Why minor units and not {@code double}/{@code BigDecimal}: binary floating point cannot
 * represent 0.10 exactly, and BigDecimal equality is scale-sensitive ({@code 1.0 != 1.00}).
 * A {@code long} of minor units is exact, cheap, maps 1:1 to the Avro {@code amountMinor}
 * field and to a Postgres {@code BIGINT}, and makes "the ledger sums to zero" a plain integer check.
 * See ADR-0008.
 */
public record Money(long amountMinor, Currency currency) implements Comparable<Money> {

    public Money {
        Objects.requireNonNull(currency, "currency");
    }

    public static Money ofMinor(long amountMinor, String currencyCode) {
        return new Money(amountMinor, Currency.getInstance(currencyCode));
    }

    /**
     * Parses a decimal amount such as {@code "1250.50"}. Rejects amounts with more decimals than the
     * currency allows instead of silently rounding: money that is rounded on input is money lost.
     */
    public static Money of(String decimalAmount, String currencyCode) {
        Currency currency = Currency.getInstance(currencyCode);
        BigDecimal value = new BigDecimal(decimalAmount);
        int digits = fractionDigits(currency);
        try {
            long minor = value.setScale(digits, RoundingMode.UNNECESSARY)
                    .movePointRight(digits)
                    .longValueExact();
            return new Money(minor, currency);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(
                    "Amount %s has more precision than %s allows (%d decimals)"
                            .formatted(decimalAmount, currencyCode, digits), e);
        }
    }

    public static Money zero(Currency currency) {
        return new Money(0, currency);
    }

    public static Money zero(String currencyCode) {
        return zero(Currency.getInstance(currencyCode));
    }

    public Money plus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.addExact(amountMinor, other.amountMinor), currency);
    }

    public Money minus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.subtractExact(amountMinor, other.amountMinor), currency);
    }

    public Money times(long factor) {
        return new Money(Math.multiplyExact(amountMinor, factor), currency);
    }

    public Money negate() {
        return new Money(Math.negateExact(amountMinor), currency);
    }

    /**
     * Percentage of this amount, rounded HALF_EVEN (banker's rounding) to the minor unit.
     * HALF_EVEN avoids the systematic upward bias of HALF_UP when applied to many lines.
     */
    public Money percent(int percent) {
        if (percent < 0 || percent > 100) {
            throw new IllegalArgumentException("percent must be 0..100 but was " + percent);
        }
        long result = BigDecimal.valueOf(amountMinor)
                .multiply(BigDecimal.valueOf(percent))
                .divide(BigDecimal.valueOf(100), 0, RoundingMode.HALF_EVEN)
                .longValueExact();
        return new Money(result, currency);
    }

    public boolean isZero() {
        return amountMinor == 0;
    }

    public boolean isPositive() {
        return amountMinor > 0;
    }

    public boolean isNegative() {
        return amountMinor < 0;
    }

    public BigDecimal toDecimal() {
        return BigDecimal.valueOf(amountMinor, fractionDigits(currency));
    }

    public String currencyCode() {
        return currency.getCurrencyCode();
    }

    @Override
    public int compareTo(Money other) {
        requireSameCurrency(other);
        return Long.compare(amountMinor, other.amountMinor);
    }

    @Override
    public String toString() {
        return toDecimal().toPlainString() + " " + currency.getCurrencyCode();
    }

    private void requireSameCurrency(Money other) {
        Objects.requireNonNull(other, "other");
        if (!currency.equals(other.currency)) {
            throw new CurrencyMismatchException(currency, other.currency);
        }
    }

    private static int fractionDigits(Currency currency) {
        // Pseudo-currencies (e.g. XAU) report -1; treat them as having no minor unit.
        return Math.max(currency.getDefaultFractionDigits(), 0);
    }
}
