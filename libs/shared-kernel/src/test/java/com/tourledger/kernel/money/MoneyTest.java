package com.tourledger.kernel.money;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MoneyTest {

    @Test
    void parsesDecimalAmountIntoMinorUnits() {
        assertThat(Money.of("1250.50", "EUR").amountMinor()).isEqualTo(125_050);
        assertThat(Money.of("1000", "JPY").amountMinor()).isEqualTo(1000);
        assertThat(Money.of("1.234", "KWD").amountMinor()).isEqualTo(1234);
    }

    @Test
    void rejectsMorePrecisionThanTheCurrencyAllowsInsteadOfRounding() {
        assertThatThrownBy(() -> Money.of("10.005", "EUR"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("precision");
    }

    @Test
    void additionIsExactWhereDoubleWouldDrift() {
        Money sum = Money.zero("EUR");
        for (int i = 0; i < 10; i++) {
            sum = sum.plus(Money.of("0.10", "EUR"));
        }
        assertThat(sum).isEqualTo(Money.of("1.00", "EUR"));
        assertThat(sum.toDecimal()).isEqualByComparingTo(new BigDecimal("1.00"));
    }

    @Test
    void refusesToMixCurrencies() {
        assertThatThrownBy(() -> Money.of("1", "EUR").plus(Money.of("1", "USD")))
                .isInstanceOf(CurrencyMismatchException.class);
    }

    @Test
    void percentUsesBankersRounding() {
        // 2.5 minor units -> rounds to even (2), 3.5 -> 4
        assertThat(Money.ofMinor(5, "EUR").percent(50).amountMinor()).isEqualTo(2);
        assertThat(Money.ofMinor(7, "EUR").percent(50).amountMinor()).isEqualTo(4);
        assertThat(Money.of("200.00", "EUR").percent(25)).isEqualTo(Money.of("50.00", "EUR"));
    }

    @Test
    void overflowFailsLoudlyInsteadOfWrapping() {
        Money max = Money.ofMinor(Long.MAX_VALUE, "EUR");
        assertThatThrownBy(() -> max.plus(Money.ofMinor(1, "EUR"))).isInstanceOf(ArithmeticException.class);
    }

    @Test
    void negateAndSignPredicates() {
        Money debit = Money.of("10.00", "EUR");
        assertThat(debit.negate().isNegative()).isTrue();
        assertThat(debit.plus(debit.negate()).isZero()).isTrue();
    }

    @Test
    void rendersHumanReadable() {
        assertThat(Money.of("1250.5", "EUR")).hasToString("1250.50 EUR");
    }
}
